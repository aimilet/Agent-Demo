/*
 * 订单 Agent：结合 MessageMemory 与订单工具，处理预订对话、工具执行和用户确认恢复。
 */
package com.fancy.taxiagent.agents;

import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ContextBuilder;
import com.fancy.taxiagent.agentbase.memory.ContextLimitException;
import com.fancy.taxiagent.agentbase.memory.ToolCallCache;
import com.fancy.taxiagent.agentbase.tool.*;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.enums.OrderInfoEnum;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import com.fancy.taxiagent.agentbase.task.ChatTaskStore;
import com.fancy.taxiagent.agentbase.task.TaskAction;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.stereotype.Service;
import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.task.TaskToolContext;
import com.fancy.taxiagent.agentbase.task.TaskToolPolicy;
import com.fancy.taxiagent.agentbase.task.TaskRules;
import com.fancy.taxiagent.agentbase.execution.MailboxException;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.fancy.taxiagent.config.ChatProperties.ORDER_AGENT_SYS_PROMPT;

@Service
@Slf4j
@RequiredArgsConstructor
public class OrderAgent {
    private final ChatModel openAiChatModel;
    private final MessageMemory messageMemory;
    private final ContextBuilder contextBuilder;
    private final ChatTaskStore tasks;
    private final ObjectMapper objectMapper;

    // 工具注入
    private final OrderTool orderTool;
    private final POISearchTool poiSearchTool;
    private final ToolRepPointerTool toolRepPointerTool;
    private final TrafficTool trafficTool;
    private final UserPOISearchTool userPOISearchTool;
    private final GeoRegeoTool geoRegeoTool;


    /**
     * 正常对话入口
     */
    public void invoke(AgentRun run, String chatId, String userId, String userMessage) {
        log.info("[OrderAgent] invoke: chatId={}, userId={}", chatId, userId);
        run.checkActive();
        contextBuilder.validateUserInput(userMessage);
        // 只有邮箱核验过的确认身份才接续调用组，缓存等待标记不能单独授权恢复。
        if (run.isConfirmationResponse()) {
            resume(run, chatId, userId, userMessage);
            return;
        }

        // 获取历史消息
        List<Message> history = new ArrayList<>(contextBuilder.loadHistory(run.task()));

        // 记录原始历史长度，用于后续只保存新增消息
        int originalHistorySize = history.size();

        // 添加用户消息
        if (!run.hasSharedInput()) {
            history.add(new UserMessage(userMessage));
            run.checkpoint(history, originalHistorySize, messageMemory);
        }
        if (run.task().action() == TaskAction.CANCEL) {
            run.guarded(() -> { tasks.cancelDraft(run.task()); return null; });
            history.add(new AssistantMessage("已取消这次叫车草稿。你可以在当前会话继续查询或开始新的下单任务。"));
            run.checkpoint(history, originalHistorySize, messageMemory);
            run.complete();
            return;
        }

        // 启动工具执行循环
        runLoopStep(history, originalHistorySize, run, chatId, userId, contextBuilder.newToolCache());
    }

    /**
     * 用户确认后恢复对话
     */
    public void resume(AgentRun run, String chatId, String userId, String feedback) {
        run.checkActive();
        contextBuilder.validateUserInput(feedback);
        var context = run.task();
        if (!context.order() || !context.feedbackRequired()) throw new com.fancy.taxiagent.agentbase.execution.MailboxException("本轮不是有效的下单任务反馈。");
        var task = tasks.get(userId, chatId, context.taskId());
        List<Message> history = new ArrayList<>(contextBuilder.loadHistory(context));
        int originalHistorySize = history.size();
        String callId = task.pendingCallId();
        // 调用 ID 只在自己的调用组内配对，前一份报价使用同 ID 的反馈不能答复当前报价。
        int pendingIndex = -1;
        for (int index = history.size() - 1; index >= 0 && callId != null; index--) {
            if (history.get(index) instanceof AssistantMessage assistant && assistant.getToolCalls().stream()
                    .anyMatch(call -> callId.equals(call.id()) && "notifyUser".equals(call.name()))) {
                pendingIndex = index;
                break;
            }
        }
        boolean answered = pendingIndex >= 0 && history.subList(pendingIndex + 1, history.size()).stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .anyMatch(response -> callId.equals(response.id()) && "notifyUser".equals(response.name()));
        if (pendingIndex < 0 || answered) throw new com.fancy.taxiagent.agentbase.execution.MailboxException("待确认调用与任务历史不一致，请重新核对任务状态。");
        run.critical(history, originalHistorySize, messageMemory, () -> run.guarded(() -> {
            // 回滚时还原本地反馈增量，通用临界段不能把回滚的确认补写成已经接受的事实。
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) history.subList(originalHistorySize, history.size()).clear();
                    }
                });
            }
            tasks.acceptFeedback(context, feedback);
            if (context.action() == TaskAction.CANCEL) tasks.cancelDraft(context);
            ToolContext toolContext = new ToolContext(TaskToolContext.data(run, userId, chatId, null));
            toolRepPointerTool.recordCalling(callId, feedback, toolContext);
            history.add(ToolResponseMessage.builder().metadata(Map.of("userFeedback", true))
                    .responses(List.of(new ToolResponseMessage.ToolResponse(callId, "notifyUser", feedback))).build());
            run.checkpoint(history, originalHistorySize, messageMemory);
            run.consumeConfirmation();
            return null;
        }));
        if (context.action() == TaskAction.CANCEL) {
            history.add(new AssistantMessage("已取消这次叫车草稿。你可以在当前会话继续查询或开始新的下单任务。"));
            run.checkpoint(history, originalHistorySize, messageMemory);
            run.complete();
            return;
        }
        if (!run.yieldIfQueued()) runLoopStep(history, history.size(), run, chatId, userId, contextBuilder.newToolCache());
    }

    /** 执行一轮流式生成，并将工具结果交回后续对话轮次。 */
    private void runLoopStep(List<Message> history, int originalHistorySize, AgentRun run, String chatId,
            String userId, ToolCallCache toolCache) {
        run.checkActive();
        if (run.yieldIfQueued()) return;
        List<ToolCallback> registered = new ArrayList<>(List.of(ToolCallbacks.from(
                orderTool, poiSearchTool, toolRepPointerTool, trafficTool, userPOISearchTool, geoRegeoTool)));
        registered.add(OrderTool.parameterCallback(orderTool));
        List<ToolCallback> callbacks = TaskToolPolicy.callbacks(run.task(), registered);
        Consumer<String> toolListener = (msg) -> run.emit(AgentEvent.tool(msg));

        List<Message> modelHistory;
        try {
            modelHistory = contextBuilder.build(ORDER_AGENT_SYS_PROMPT, run.task(), run.assignment(), history, callbacks);
        } catch (ContextLimitException e) {
            run.checkpoint(history, originalHistorySize, messageMemory);
            AgentStreamSupport.fail(run, e);
            return;
        }
        Prompt prompt = new Prompt(modelHistory, OpenAiChatOptions.builder()
                .model(contextBuilder.model())
                .maxTokens(contextBuilder.responseReserveTokens())
                .streamUsage(true)
                .toolCallbacks(callbacks)
                .toolContext(TaskToolContext.data(run, userId, chatId, toolListener))
                .internalToolExecutionEnabled(false)
                .build());

        StringBuilder contentBuffer = new StringBuilder();
        AtomicReference<AssistantMessage> assistantMessageRef = new AtomicReference<>();

        run.reserveModel(contextBuilder.estimate(prompt), contextBuilder.responseReserveTokens());
        run.subscribe(this.openAiChatModel.stream(prompt).publishOn(Schedulers.boundedElastic()),
                        chatResponse -> {
                            contextBuilder.recordUsage(chatResponse, prompt);
                            Generation generation = chatResponse.getResult();
                            if (generation == null)
                                return;

                            AssistantMessage msg = generation.getOutput();
                            String content = msg.getText();
                            if (content != null && !content.isEmpty()) {
                                run.emit(AgentEvent.message(content));
                                contentBuffer.append(content);
                            }
                            assistantMessageRef.set(msg);
                        },
                        () -> {
                            try {
                                AssistantMessage finalMsg = assistantMessageRef.get();
                                if (finalMsg == null) {
                                    // 保存新增的消息（从原始历史长度开始的子列表）
                                    run.checkpoint(history, originalHistorySize, messageMemory);
                                    run.complete();
                                    return;
                                }

                                AssistantMessage build = AssistantMessage.builder()
                                        .content(contentBuffer.toString())
                                        .properties(finalMsg.getMetadata())
                                        .toolCalls(finalMsg.getToolCalls())
                                        .build();
                                history.add(build);

                                List<AssistantMessage.ToolCall> toolCalls = finalMsg.getToolCalls();

                                if (!toolCalls.isEmpty()) {
                                    handleToolCalls(toolCalls, history, originalHistorySize, run, chatId, userId, toolCache);
                                } else {
                                    // 纯文本回复，保存新增的消息并结束
                                    run.checkpoint(history, originalHistorySize, messageMemory);
                                    run.complete();
                                }
                            } catch (RuntimeException e) {
                                AgentStreamSupport.fail(run, e);
                            }
                        });
    }

    /** 工具组整体落入临界段，确认之后或新输入到达后的调用保留配对但不再派发。 */
    private void handleToolCalls(List<AssistantMessage.ToolCall> toolCalls, List<Message> history,
            int originalHistorySize, AgentRun run, String chatId, String userId, ToolCallCache toolCache) {
        run.critical(history, originalHistorySize, messageMemory, () -> {
            List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
            Consumer<String> listener = message -> run.emit(AgentEvent.tool(message));
            ToolContext toolContext = new ToolContext(TaskToolContext.data(run, userId, chatId, listener));
            AssistantMessage.ToolCall confirmation = null;
            for (AssistantMessage.ToolCall call : toolCalls) {
                if ("notifyUser".equals(call.name()) && confirmation == null) {
                    confirmation = call;
                    continue;
                }
                ToolCallCache.Result result = !TaskToolPolicy.allowed(run.task(), call.name())
                        ? new ToolCallCache.Result("本任务未开放该工具，未执行。", null)
                        : confirmation != null || run.hasQueuedInput()
                        ? new ToolCallCache.Result("本次未执行：等待确认或收到新的用户消息，请按最新信息重新选择工具。", null)
                        : dispatchTool(call, run, toolCache, toolContext);
                toolRepPointerTool.recordCalling(call.id(), result.data(), toolContext);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                        contextBuilder.toolResult(call.id(), call.name(), result)));
            }
            if (!responses.isEmpty()) history.add(ToolResponseMessage.builder().responses(responses).build());
            if (confirmation != null) handleNotifyUser(confirmation, history, originalHistorySize, run, chatId, toolContext);
        });
        if (!run.yieldIfQueued()) runLoopStep(history, originalHistorySize, run, chatId, userId, toolCache);
    }

    /** 核验真实报价状态并保存确认；新消息已入队时不发布旧参数的确认事件。 */
    private void handleNotifyUser(AssistantMessage.ToolCall toolCall, List<Message> history,
            int originalHistorySize, AgentRun run, String chatId, ToolContext toolContext) {
        String readiness = run.tool(toolCall, () -> new ToolCallCache.Result(orderTool.notifyUser(toolContext), null)).data();
        if (readiness != null && !readiness.isEmpty()) {
            toolRepPointerTool.recordCalling(toolCall.id(), readiness, toolContext);
            history.add(ToolResponseMessage.builder().responses(List.of(
                    new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), readiness))).build());
            return;
        }
        var context = run.task();
        var task = tasks.get(context.userId(), chatId, context.taskId());
        Map<String, String> orderParams = new HashMap<>();
        for (OrderInfoEnum field : OrderInfoEnum.values()) {
            if (field != OrderInfoEnum.MONGO_TRACE_ID && task.state().containsKey(field.name()))
                orderParams.put(field.name(), task.state().get(field.name()));
        }
        if (task.state().containsKey("EST_TIME")) orderParams.put("EST_TIME", task.state().get("EST_TIME"));
        try {
            String orderJson = objectMapper.writeValueAsString(orderParams);
            boolean paused = run.pauseForConfirmation(AgentEvent.comfirm(orderJson), () -> {
                run.checkpoint(history, originalHistorySize, messageMemory);
                tasks.publishConfirmation(context, context.requestId(), toolCall.id());
                run.emit(new AgentEvent("task", tasks.get(context.userId(), context.chatId(), context.taskId()).view()));
            });
            if (!paused) {
                String deferred = "本次未请求确认：收到新的用户消息，将先处理更新。";
                toolRepPointerTool.recordCalling(toolCall.id(), deferred, toolContext);
                history.add(ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), deferred))).build());
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("订单确认信息序列化失败", invalid);
        }
    }

    /** 参数拒绝发生在真实派发前，可交还模型纠正；进入业务工具后的失败仍由运行控制隔离。 */
    private ToolCallCache.Result dispatchTool(AssistantMessage.ToolCall call, AgentRun run,
            ToolCallCache cache, ToolContext toolContext) {
        try {
            JsonNode root = call.arguments() == null || call.arguments().isBlank()
                    ? objectMapper.createObjectNode() : objectMapper.readTree(call.arguments());
            if (root == null || !root.isObject()) throw new IllegalArgumentException("工具参数必须为 JSON 对象");
            if ("saveNewOrderParam".equals(call.name())) parseOrderParameters(root);
            if ("getEstRouteAndPrice".equals(call.name()) && !root.path("noRoute").isBoolean())
                throw new IllegalArgumentException("noRoute 必须为布尔值");
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException | MailboxException invalid) {
            return new ToolCallCache.Result("工具参数不符合定义，未执行。请按当前 schema 的字段、类型和范围修正；订单槽位值均须使用字符串。", null);
        }
        return run.tool(call, () -> cache.execute(call.name(), call.arguments(), call.id(),
                () -> executeTool(call.name(), call.arguments(), toolContext)));
    }

    /** 只接受正式 params.slots 结构，复用业务字段校验，未验证的对象不进入保存工具。 */
    private OrderTool.OrderParams parseOrderParameters(JsonNode root) {
        JsonNode params = root.path("params"), values = params.path("slots");
        if (!root.isObject() || root.size() != 1 || !params.isObject() || params.size() != 1
                || !values.isObject() || values.isEmpty() || values.size() > TaskRules.INPUT_FIELDS.size())
            throw new IllegalArgumentException("订单参数结构非法");
        Map<OrderInfoEnum, String> slots = new HashMap<>();
        var fields = values.fields();
        while (fields.hasNext()) {
            var field = fields.next();
            OrderInfoEnum key = OrderInfoEnum.valueOf(field.getKey());
            if (!field.getValue().isTextual()) throw new IllegalArgumentException("订单槽位必须是字符串");
            String value = field.getValue().textValue();
            TaskRules.inputField(key, value);
            slots.put(key, value);
        }
        return new OrderTool.OrderParams(slots);
    }

    /** 解析工具参数并调用现有业务工具，异常通过简短结果交还模型。 */
    private String executeTool(String toolName, String jsonArgs, ToolContext toolContext) {
        try {
            JsonNode rootNode = (jsonArgs == null || jsonArgs.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(jsonArgs);

            switch (toolName) {
                // ====== OrderTool ======
                case "saveNewOrderParam" -> {
                    return orderTool.saveNewOrderParam(parseOrderParameters(rootNode), toolContext);
                }
                case "isNewOrderReady" -> {
                    return orderTool.isNewOrderReady(toolContext);
                }
                case "getEstRouteAndPrice" -> {
                    JsonNode noRoute = rootNode.get("noRoute");
                    if (noRoute == null || !noRoute.isBoolean()) throw new IllegalArgumentException("noRoute 必须是布尔值");
                    return orderTool.getEstRouteAndPrice(noRoute.booleanValue(), toolContext);
                }
                case "markOrderReadyForCreate" -> {
                    return orderTool.markOrderReadyForCreate(toolContext);
                }
                case "createOrder" -> {
                    return orderTool.createOrder(toolContext);
                }
                case "explainPrice" -> {
                    return orderTool.explainPrice(toolContext);
                }

                // ====== POISearchTool ======
                case "searchPOIsByKeyword" -> {
                    String keyword = rootNode.has("keyword") ? rootNode.get("keyword").asText() : null;
                    String city = rootNode.has("city") ? rootNode.get("city").asText() : null;
                    return poiSearchTool.searchPOIsByKeyword(keyword, city, toolContext);
                }

                // ====== ToolRepPointerTool ======
                case "getToolResponse" -> {
                    return toolRepPointerTool.recall(rootNode, toolContext);
                }

                // ====== TrafficTool ======
                case "getFlightInfo" -> {
                    String number = rootNode.get("number").asText();
                    return trafficTool.getFlightInfo(number, toolContext);
                }

                // ====== UserPOISearchTool ======
                case "listUserPOIs" -> {
                    return userPOISearchTool.listUserPOIs(toolContext);
                }
                case "getUserPOIDetailByTag" -> {
                    String poiTag = rootNode.get("poiTag").asText();
                    return userPOISearchTool.getUserPOIDetailByTag(poiTag, toolContext);
                }
                case "searchUserPOIDetail" -> {
                    String poiName = rootNode.get("poiName").asText();
                    return userPOISearchTool.searchUserPOIDetail(poiName, toolContext);
                }

                // ====== GeoRegeoTool ======
                case "regeo" -> {
                    String longtitude = rootNode.get("longitude").asText();
                    String latitude = rootNode.get("latitude").asText();
                    return geoRegeoTool.regeo(Double.parseDouble(longtitude), Double.parseDouble(latitude), toolContext);
                }

                case "geo" -> {
                    String address = rootNode.get("address").asText();
                    String city = rootNode.has("city") ? rootNode.get("city").asText() : "";
                    return geoRegeoTool.geo(address, city, toolContext);
                }

                default -> {
                    return "Unknown tool: " + toolName;
                }
            }
        } catch (Exception e) {
            log.warn("[OrderAgent] 工具执行失败: type={}", e.getClass().getSimpleName());
            return "工具执行失败，请检查参数或稍后重试。";
        }
    }
}


