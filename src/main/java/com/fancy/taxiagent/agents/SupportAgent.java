/*
 * 客服 Agent：结合 MessageMemory、订单/工单及 RAG 工具生成流式客服回复。
 * RULES 任务由 RuleAnswerEvidence 核验并渲染资料原文，未经核验的候选文本不对外发送。
 */
package com.fancy.taxiagent.agents;

import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ContextBuilder;
import com.fancy.taxiagent.agentbase.memory.ContextLimitException;
import com.fancy.taxiagent.agentbase.memory.ToolCallCache;
import com.fancy.taxiagent.agentbase.rag.RuleAnswerEvidence;
import com.fancy.taxiagent.agentbase.task.ChatIntent;
import com.fancy.taxiagent.agentbase.tool.OrderSearchTool;
import com.fancy.taxiagent.agentbase.tool.RagTool;
import com.fancy.taxiagent.agentbase.tool.TicketTool;
import com.fancy.taxiagent.agentbase.tool.ToolRepPointerTool;
import com.fancy.taxiagent.agentbase.tool.TaskInfoTool;
import com.fancy.taxiagent.domain.dto.AgentEvent;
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
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;
import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.execution.TaskAgentRun;
import com.fancy.taxiagent.agentbase.task.TaskToolContext;
import com.fancy.taxiagent.agentbase.task.TaskToolPolicy;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.fancy.taxiagent.config.ChatProperties.SUPPORT_AGENT_SYS_PROMPT;

@Service
@Slf4j
@RequiredArgsConstructor
public class SupportAgent {
    private final ChatModel openAiChatModel;
    private final MessageMemory messageMemory;
    private final ContextBuilder contextBuilder;
    private final ObjectMapper objectMapper;

    // 工具注入
    private final OrderSearchTool orderSearchTool;
    private final TicketTool ticketTool;
    private final ToolRepPointerTool toolRepPointerTool;
    private final TaskInfoTool taskInfoTool;
    private final RagTool ragTool;


    /**
     * 正常对话入口
     */
    public void invoke(AgentRun run, String chatId, String userId, String userMessage) {
        log.info("[SupportAgent] invoke: chatId={}, userId={}", chatId, userId);
        run.checkActive();
        contextBuilder.validateUserInput(userMessage);

        // 获取历史消息
        List<Message> history = new ArrayList<>(contextBuilder.loadHistory(run.task()));

        // 记录原始历史长度，用于后续只保存新增消息
        int originalHistorySize = history.size();

        // 添加用户消息
        if (!run.hasSharedInput()) {
            history.add(new UserMessage(userMessage));
            run.checkpoint(history, originalHistorySize, messageMemory);
        }

        // 启动工具执行循环
        runLoopStep(history, originalHistorySize, run, chatId, userId, contextBuilder.newToolCache(),
                run.task().intent() == ChatIntent.RULES ? new RuleAnswerEvidence(objectMapper) : null);
    }

    /** 执行一轮流式生成，并将工具结果交回后续对话轮次。 */
    private void runLoopStep(List<Message> history, int originalHistorySize, AgentRun run, String chatId,
            String userId, ToolCallCache toolCache, RuleAnswerEvidence rules) {
        run.checkActive();
        if (run.yieldIfQueued()) return;
        List<ToolCallback> callbacks = TaskToolPolicy.callbacks(run.task(), List.of(ToolCallbacks.from(
                orderSearchTool, ticketTool, toolRepPointerTool, ragTool, taskInfoTool)));
        Consumer<String> toolListener = (msg) -> run.emit(AgentEvent.tool(msg));

        List<Message> modelHistory;
        try {
            modelHistory = contextBuilder.build(SUPPORT_AGENT_SYS_PROMPT + (rules == null ? "" : "\n" + RuleAnswerEvidence.PROMPT),
                    run.task(), run.assignment(), history, callbacks);
        } catch (ContextLimitException e) {
            run.checkpoint(history, originalHistorySize, messageMemory);
            AgentStreamSupport.fail(run, e);
            return;
        }
        Prompt prompt = new Prompt(modelHistory, OpenAiChatOptions.builder()
                .model(contextBuilder.model())
                .maxTokens(contextBuilder.responseReserveTokens())
                .streamUsage(true)
                .responseFormat(rules == null ? null : new ResponseFormat(ResponseFormat.Type.JSON_OBJECT, null))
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
                            if (generation == null) {
                                return;
                            }
                            AssistantMessage msg = generation.getOutput();
                            String content = msg.getText();
                            if (content != null && !content.isEmpty()) {
                                // 规则候选文本先缓冲，核验出处前不能把模型的政策判断发送给用户。
                                if (rules == null) run.emit(AgentEvent.message(content));
                                contentBuffer.append(content);
                            }
                            assistantMessageRef.set(msg);
                        },
                        () -> {
                            try {
                                AssistantMessage finalMsg = assistantMessageRef.get();
                                if (finalMsg == null) {
                                    if (rules != null) throw new com.fancy.taxiagent.agentbase.execution.MailboxException("本次规则答复未取得可核验的结果。");
                                    // 保存新增的消息（从原始历史长度开始的子列表）
                                    run.checkpoint(history, originalHistorySize, messageMemory);
                                    run.complete();
                                    return;
                                }

                                List<AssistantMessage.ToolCall> toolCalls = finalMsg.getToolCalls();
                                String answer = rules == null ? contentBuffer.toString()
                                        : toolCalls.isEmpty() ? rules.answer(contentBuffer.toString()) : "";
                                if (rules != null && toolCalls.isEmpty() && !rules.hasSelectedSources() && run instanceof TaskAgentRun child)
                                    child.unresolvedQuery();
                                AssistantMessage build = AssistantMessage.builder()
                                        .content(answer)
                                        .properties(finalMsg.getMetadata())
                                        .toolCalls(finalMsg.getToolCalls())
                                        .build();
                                history.add(build);

                                if (!toolCalls.isEmpty()) {
                                    handleToolCalls(toolCalls, history, originalHistorySize, run, chatId, userId, toolCache, rules);
                                } else {
                                    // 纯文本回复，保存新增的消息并结束
                                    run.checkpoint(history, originalHistorySize, messageMemory);
                                    if (rules != null) run.emit(AgentEvent.message(answer));
                                    run.complete();
                                }
                            } catch (RuntimeException e) {
                                AgentStreamSupport.fail(run, e);
                            }
                        });
    }

    /** 顺序处理并保存完整工具组，新输入出现后为未派发调用补齐明确的未执行结果。 */
    private void handleToolCalls(List<AssistantMessage.ToolCall> toolCalls, List<Message> history,
            int originalHistorySize, AgentRun run, String chatId, String userId, ToolCallCache toolCache, RuleAnswerEvidence rules) {
        run.critical(history, originalHistorySize, messageMemory, () -> {
            List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
            Consumer<String> listener = message -> run.emit(AgentEvent.tool(message));
            ToolContext toolContext = new ToolContext(TaskToolContext.data(run, userId, chatId, listener));
            for (AssistantMessage.ToolCall call : toolCalls) {
                // 新输入已经入队时不派发基于旧参数的工具，保留明确的未执行响应。
                ToolCallCache.Result result = !TaskToolPolicy.allowed(run.task(), call.name())
                        ? new ToolCallCache.Result("本任务未开放该工具，未执行。", null)
                        : run.hasQueuedInput()
                        ? new ToolCallCache.Result("本次未执行：收到新的用户消息，请基于最新信息重新选择工具。", null)
                        : run.tool(call, () -> toolCache.execute(call.name(), call.arguments(), call.id(),
                                () -> executeTool(call.name(), call.arguments(), toolContext)));
                toolRepPointerTool.recordCalling(call.id(), result.data(), toolContext);
                if (rules != null && "searchKnowledgeBase".equals(call.name())) rules.record(result.data());
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                        contextBuilder.toolResult(call.id(), call.name(), result)));
            }
            history.add(ToolResponseMessage.builder().responses(responses).build());
        });
        if (!run.yieldIfQueued()) runLoopStep(history, originalHistorySize, run, chatId, userId, toolCache, rules);
    }



    /** 解析工具参数并调用现有业务工具，异常通过简短结果交还模型。 */
    private String executeTool(String toolName, String jsonArgs, ToolContext toolContext) {
        try {
            JsonNode rootNode = (jsonArgs == null || jsonArgs.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(jsonArgs);

            switch (toolName) {
                case "getTaskFacts" -> { return taskInfoTool.getTaskFacts(toolContext); }
                // ====== OrderSearchTool ======
                case "searchOrderById" -> {
                    String orderId = rootNode.get("orderId").asText();
                    return orderSearchTool.searchOrderById(orderId, toolContext);
                }
                case "searchOrdersByTime" -> {
                    String startTime = rootNode.get("startTime").asText();
                    String endTime = rootNode.get("endTime").asText();
                    return orderSearchTool.searchOrdersByTime(startTime, endTime, toolContext);
                }
                case "searchOrdersByCount" -> {
                    Integer limit = rootNode.has("limit") ? rootNode.get("limit").asInt() : null;
                    return orderSearchTool.searchOrdersByCount(limit, toolContext);
                }
                case "verifyCancelConditions" -> {
                    String orderId = rootNode.get("orderId").asText();
                    return orderSearchTool.verifyCancelConditions(orderId, toolContext);
                }
                case "cancelOrder" -> {
                    String orderId = rootNode.get("orderId").asText();
                    String reason = rootNode.get("reason").asText();
                    return orderSearchTool.cancelOrder(orderId, reason, toolContext);
                }
                case "modifyOrderDestination" -> {
                    String orderId = rootNode.get("orderId").asText();
                    String newDestAddress = rootNode.get("newDestAddress").asText();
                    String newDestLng = rootNode.get("newDestLng").asText();
                    String newDestLat = rootNode.get("newDestLat").asText();
                    return orderSearchTool.modifyOrderDestination(orderId, newDestAddress, newDestLng, newDestLat,
                            toolContext);
                }

                // ====== TicketTool ======
                case "createTicket" -> {
                    String orderId = rootNode.has("orderId") ? rootNode.get("orderId").asText(null) : null;
                    String title = rootNode.get("title").asText();
                    String content = rootNode.get("content").asText();
                    Integer priority = rootNode.has("priority") ? rootNode.get("priority").asInt() : null;
                    Integer type = rootNode.get("type").asInt();
                    return ticketTool.createTicket(orderId, title, content, priority, type, toolContext);
                }
                case "queryTicketProgress" -> {
                    String ticketId = rootNode.has("ticketId") ? rootNode.get("ticketId").asText(null) : null;
                    return ticketTool.queryTicketProgress(ticketId, toolContext);
                }
                case "queryUnfinishedTickets" -> {
                    Integer limit = rootNode.has("limit") ? rootNode.get("limit").asInt() : null;
                    return ticketTool.queryUnfinishedTickets(limit, toolContext);
                }
                case "escalateTicket" -> {
                    String ticketId = rootNode.get("ticketId").asText();
                    String reason = rootNode.get("reason").asText();
                    Integer targetLevel = rootNode.get("targetLevel").asInt();
                    return ticketTool.escalateTicket(ticketId, reason, targetLevel, toolContext);
                }
                case "appendUserMessage" -> {
                    String content = rootNode.get("content").asText();
                    String ticketId = rootNode.get("ticketId").asText();
                    return ticketTool.appendUserMessage(content, ticketId, toolContext);
                }

                // ====== ToolRepPointerTool ======
                case "getToolResponse" -> {
                    return toolRepPointerTool.recall(rootNode, toolContext);
                }

                // ====== RagTool (Agentic RAG) ======
                case "searchKnowledgeBase" -> {
                    String queryStr = null;
                    if (rootNode.hasNonNull("queryStr")) {
                        queryStr = rootNode.get("queryStr").asText();
                    } else if (rootNode.hasNonNull("query")) {
                        queryStr = rootNode.get("query").asText();
                    } else if (rootNode.hasNonNull("question")) {
                        queryStr = rootNode.get("question").asText();
                    }

                    if (queryStr == null || queryStr.isBlank()) {
                        return "Missing required argument: queryStr";
                    }
                    return ragTool.searchKnowledgeBase(queryStr, toolContext);
                }

                default -> {
                    return "Unknown tool: " + toolName;
                }
            }
        } catch (Exception e) {
            log.warn("[SupportAgent] 工具执行失败: type={}", e.getClass().getSimpleName());
            return "工具执行失败，请检查参数或稍后重试。";
        }
    }
}


