/** 每轮任务路由：以原话、任务索引和近期对话选择专家，任务状态与确认不占住整个聊天。 */
package com.fancy.taxiagent.service.impl;

import com.alibaba.cloud.ai.dashscope.chat.DashScopeChatOptions;
import com.alibaba.cloud.ai.dashscope.api.DashScopeResponseFormat;
import com.fancy.taxiagent.agentbase.chatinfo.ChatManager;
import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agents.*;
import com.fancy.taxiagent.domain.dto.*;
import com.fancy.taxiagent.domain.enums.OrderInfoEnum;
import com.fancy.taxiagent.service.ChatService;
import com.fancy.taxiagent.service.base.ClassificationCache;
import com.fancy.taxiagent.service.base.TaskCoordinator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Service;
import java.util.*;
import static com.fancy.taxiagent.config.ChatProperties.CLASSIFIER_SYS_PROMPT;

@Service
@Slf4j
public class ChatServiceImpl implements ChatService {
    /** 分类模型由部署配置选择；默认使用已验证可用的稳定别名，不自动切换供应商或重试其他模型。 */
    @Value("${chat.routing.model:qwen-plus}")
    private String classifierModel = "qwen-plus";
    private final ChatClient chatClient;
    private final MessageMemory memory;
    private final ContextBuilder context;
    private final OrderAgent order;
    private final DailyAgent daily;
    private final SupportAgent support;
    private final FallbackAgent fallback;
    private final ChatManager chats;
    private final ClassificationCache cache;
    private final ChatTaskStore tasks;
    private final ObjectMapper json;
    private final TaskCoordinator coordinator;

    public ChatServiceImpl(MessageMemory memory, ContextBuilder context, OrderAgent order, FallbackAgent fallback,
            DailyAgent daily, SupportAgent support, ChatManager chats, ClassificationCache cache,
            ChatTaskStore tasks, ObjectMapper json, TaskCoordinator coordinator, @Qualifier("dashScopeChatModel") ChatModel model) {
        this.memory = memory;
        this.context = context;
        this.order = order;
        this.fallback = fallback;
        this.daily = daily;
        this.support = support;
        this.chats = chats;
        this.cache = cache;
        this.tasks = tasks;
        this.json = json.copy().deactivateDefaultTyping().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.coordinator = coordinator;
        this.chatClient = ChatClient.builder(model).build();
    }

    /** 错误模型标识在启动时拒绝，避免请求进入邮箱后才发现空值或控制字符。 */
    @PostConstruct
    void validateClassifierModel() {
        if (classifierModel == null || !classifierModel.matches("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}")) {
            throw new IllegalArgumentException("chat.routing.model 格式非法");
        }
    }

    /** 会话执行权先校验，每次输入独立路由，旧 ORDER 标签不覆盖新的询问。 */
    @Override public void chat(String chatId, ChatParamDTO input, AgentRun run, String userId, ChatMailboxStore.Kind route) {
        validate(chatId, input, run, userId, true);
        if (chats.isLocked(chatId)) {
            run.emit(AgentEvent.notify("这个聊天已经关闭，请恢复会话或开启新会话继续。"));
            run.complete();
            return;
        }
        run.guarded(() -> { chats.ensureChat(userId, chatId, input.getPrompt()); return null; });
        TaskPlan plan = decide(chatId, userId, input, route, run);
        dispatchPlan(chatId, userId, input, plan, run);
    }

    /** 显式恢复同样核对任务版本，只允许目标任务的确认或参数反馈。 */
    @Override public void resume(String chatId, ChatParamDTO input, AgentRun run, String userId) {
        validate(chatId, input, run, userId, false);
        tasks.validateSubmission(userId, chatId, input.getTaskId(), input.getConfirmationId(), true);
        TaskPlan plan = decide(chatId, userId, input, ChatMailboxStore.Kind.RESUME, run);
        if (plan.steps().stream().noneMatch(step -> step.intent() == ChatIntent.ORDER)) throw new MailboxException("恢复入口需要包含目标订单的确认或参数反馈。");
        dispatchPlan(chatId, userId, input, plan, run);
    }

    /** 输入和归属必须在任务、历史及分类模型之前校验。 */
    private void validate(String chatId, ChatParamDTO input, AgentRun run, String userId, boolean allowMissing) {
        run.checkActive();
        if (input == null) throw new ContextLimitException("消息不能为空。");
        context.validateUserInput(input.getPrompt());
        TaskRules.identity(userId, chatId, input.getTaskId());
        if (input.getRequestId() == null || !input.getRequestId().matches("[A-Za-z0-9_-]{1,64}"))
            throw new MailboxException("缺少有效请求身份。");
        if (input.getIntentHint() != null) ChatIntent.parse(input.getIntentHint());
        memory.requireAccess(userId, chatId, allowMissing);
    }

    /** 单任务保留直接分发，复合请求由协调器维护依赖和统一结束出口。 */
    private void dispatchPlan(String chatId, String userId, ChatParamDTO input, TaskPlan plan, AgentRun run) {
        plan.validate(coordinator.maximum(), input.getPrompt());
        if (plan.steps().size() == 1) {
            var step = plan.steps().getFirst();
            dispatch(chatId, userId, input, new TaskDecision(step.intent(), step.action(), step.taskId()), run);
        } else coordinator.invoke(plan, chatId, userId, input, run,
                (child, original) -> invokeExpert(chatId, userId, input, child.task(), child));
    }

    /** 绑定与请求记录同事务提交，确认始终验证真实原话与最新报价。 */
    private void dispatch(String chatId, String userId, ChatParamDTO input, TaskDecision decision, AgentRun run) {
        if (decision.intent() == ChatIntent.DANGER) {
            run.emit(AgentEvent.notify(ChatIntent.DANGER.name()));
            run.emit(AgentEvent.message("该请求不被支持，请换个内容继续。"));
            run.complete();
            return;
        }
        if (decision.action() == TaskAction.CONFIRM && (!TaskRules.approval(input.getPrompt()) || input.getConfirmationId() == null))
            throw new MailboxException("请明确确认订单，并携带最新确认 ID。");
        if (decision.action() == TaskAction.CANCEL && !TaskRules.cancellation(input.getPrompt()))
            throw new MailboxException("请明确说明是否取消当前叫车草稿。");
        TaskContext bound = run.guarded(() -> {
            TaskContext task = tasks.bind(userId, chatId, input.getRequestId(), decision.intent(), decision.action(),
                    input.getTaskId(), decision.taskId(), input.getConfirmationId());
            run.bindTask(task);
            return task;
        });
        invokeExpert(chatId, userId, input, bound, run);
    }

    /** 专家仅使用已验证的运行上下文，子问题由 ContextBuilder 的分配数据限定。 */
    private void invokeExpert(String chatId, String userId, ChatParamDTO input, TaskContext bound, AgentRun run) {
        run.emit(new AgentEvent("task", tasks.get(userId, chatId, bound.taskId()).view()));
        run.emit(AgentEvent.notify(bound.intent().name()));
        log.info("路由会话任务: taskId={}, intent={}, action={}", bound.taskId(), bound.intent(), bound.action());
        if (bound.intent() == ChatIntent.ORDER_QUERY && bound.referenceTaskId() != null) {
            ChatTask reference = tasks.get(userId, chatId, bound.referenceTaskId());
            // 编号段也可能生成短订单号；含数字的查单交给只读专家校验，不能被当前草稿直接回复覆盖。
            if (reference.orderId() == null && (TaskRules.approval(input.getPrompt())
                    || input.getPrompt().matches(".*(这单|当前|刚才|司机|草稿|报价|继续|确认).*" ))
                    && !input.getPrompt().matches(".*[0-9]{1,19}.*")) {
                showDraft(reference, bound, input.getPrompt(), run);
                return;
            }
        }
        switch (bound.intent()) {
            case ORDER -> order.invoke(run, chatId, userId, input.getPrompt());
            case WEATHER, DAILY -> daily.invoke(run, chatId, userId, input.getPrompt());
            case RULES, ORDER_QUERY, SUPPORT -> support.invoke(run, chatId, userId, input.getPrompt());
            case OTHER -> fallback.invoke(run, chatId, userId, input.getPrompt());
            default -> throw new MailboxException("任务路由非法。");
        }
    }

    /** 查看待确认草稿使用只读任务，保留原确认调用和报价，不能伪造已创建的订单。 */
    private void showDraft(ChatTask orderTask, TaskContext context, String prompt, AgentRun run) {
        List<Message> history = new ArrayList<>(this.context.loadHistory(context));
        int original = history.size();
        if (!run.hasSharedInput()) history.add(new UserMessage(prompt));
        String message = "当前下单任务尚未创建订单。\n行程：" + orderTask.state().getOrDefault("START_ADDRESS", "出发地待补充")
                + " → " + orderTask.state().getOrDefault("END_ADDRESS", "目的地待补充")
                + (orderTask.state().containsKey("EST_PRICE") ? "\n预估费用：" + orderTask.state().get("EST_PRICE") + " 元。" : "\n还需补充行程信息后计算报价。")
                + (orderTask.status() == ChatTask.Status.WAITING_CONFIRMATION && !orderTask.quarantined()
                        ? "\n请点击当前订单草稿的“查看并确认”，核对后确认或修改。" : "\n可以继续补充或修改这份草稿。");
        history.add(new AssistantMessage(message));
        run.checkpoint(history, original, memory);
        run.emit(AgentEvent.message(message));
        if (run instanceof TaskAgentRun child) child.authoritativeQuery();
        // 重新读取权威版本，并成组发布任务与确认事件，防止并行查询在两者之间替换前端的报价归属。
        run.guarded(() -> {
            ChatTask latest = tasks.get(context.userId(), context.chatId(), orderTask.taskId());
            run.emit(new AgentEvent("task", latest.view()));
            if (latest.status() == ChatTask.Status.WAITING_CONFIRMATION && !latest.quarantined()
                    && latest.confirmationId() != null && latest.pendingCallId() != null) {
                Map<String, String> quote = new LinkedHashMap<>();
                for (OrderInfoEnum field : OrderInfoEnum.values()) if (field != OrderInfoEnum.MONGO_TRACE_ID && latest.state().containsKey(field.name()))
                    quote.put(field.name(), latest.state().get(field.name()));
                if (latest.state().containsKey("EST_TIME")) quote.put("EST_TIME", latest.state().get("EST_TIME"));
                run.emit(AgentEvent.comfirm(encode(quote)));
            }
            return null;
        });
        run.complete();
    }

    /** 确认原话与演示入口可确定路由；其他文本连同近期对话和任务索引交给分类模型。 */
    private TaskPlan decide(String chatId, String userId, ChatParamDTO input, ChatMailboxStore.Kind route, AgentRun run) {
        String text = input.getPrompt();
        if (input.getConfirmationId() != null && TaskRules.approval(text)) return TaskPlan.single(new TaskDecision(ChatIntent.ORDER, TaskAction.CONFIRM, input.getTaskId()), text);
        if (input.getConfirmationId() != null && TaskRules.cancellation(text)) return TaskPlan.single(new TaskDecision(ChatIntent.ORDER, TaskAction.CANCEL, input.getTaskId()), text);
        if (route == ChatMailboxStore.Kind.ORDER) {
            TaskAction action = TaskRules.cancellation(text) ? TaskAction.CANCEL
                    : text.matches(".*(改|换|修改|更正).*" ) ? TaskAction.UPDATE
                    : text.matches(".*(新建.{0,4}订单|再叫.{0,4}车|另.{0,4}一单).*" ) ? TaskAction.NEW : TaskAction.CONTINUE;
            return TaskPlan.single(new TaskDecision(ChatIntent.ORDER, action, input.getTaskId()), text);
        }
        if (route == ChatMailboxStore.Kind.DAILY) return TaskPlan.single(new TaskDecision(text.matches(".*(天气|下雨|预报|温度|空气|降水).*" )
                ? ChatIntent.WEATHER : ChatIntent.DAILY, TaskAction.QUERY, input.getTaskId()), text);
        // 界面的明确查看动作只读取已验证归属的草稿，不再经过模型分类，也不附加或消费下单授权。
        if (route == ChatMailboxStore.Kind.CHAT && Set.of("查看当前下单草稿", "查看下单草稿").contains(text.trim()))
            return TaskPlan.single(new TaskDecision(ChatIntent.ORDER_QUERY, TaskAction.QUERY, input.getTaskId()), text);
        // 不将普通的“好的”当作尚未完成订单的授权；它由通用对话任务接收。
        if (input.getConfirmationId() == null && input.getTaskId() == null && Set.of("好的", "好", "谢谢", "知道了", "了解了", "嗯").contains(text.trim()))
            return TaskPlan.single(new TaskDecision(ChatIntent.OTHER, TaskAction.QUERY, null), text);
        List<ChatTask> taskIndex = tasks.list(userId, chatId, 32);
        List<Map<String, Object>> index = taskIndex.stream().filter(task -> task.intent() != ChatIntent.COORDINATOR).limit(8).map(task -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("taskId", task.taskId()); value.put("intent", task.intent().name()); value.put("status", task.status().name());
            value.put("version", task.draftRevision());
            if (task.referenceTaskId() != null) value.put("referenceTaskId", task.referenceTaskId());
            if (task.orderId() != null) value.put("orderId", task.orderId());
            value.put("hasQuoteConfirmation", task.confirmationId() != null && task.pendingCallId() != null);
            for (String key : List.of("START_ADDRESS", "END_ADDRESS", "VEHICLE_TYPE", "IS_RESERVATION", "IS_EXPEDITED"))
                if (task.state().containsKey(key)) value.put(key, task.state().get(key));
            return value;
        }).toList();
        List<Map<String, Object>> recent = memory.get(userId, chatId, 6).stream().map(message -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("role", message.getMessageType().name());
            String body = message.getText();
            value.put("text", body == null ? "" : body.substring(0, Math.min(body.length(), 1000)));
            Object taskId = message.getMetadata().get(TaskMessages.TASK_ID);
            if (taskId instanceof String) value.put("taskId", taskId);
            return value;
        }).toList();
        // 提示协议版本参与缓存身份，领域边界调整后不能继续复用旧计划。
        String feature = encode(Map.of("protocol", "bounded_task_plan_v5", "model", classifierModel, "taskHint", Objects.toString(input.getTaskId(), ""), "intentHint", Objects.toString(input.getIntentHint(), ""), "tasks", index));
        String history = encode(recent);
        String answer = cache.get(feature, history, text);
        if (answer == null) {
            String data = encode(Map.of("taskContext", jsonTree(feature), "recentConversation", recent, "currentMessage", text));
            int estimated = context.validateAuxiliaryInput(CLASSIFIER_SYS_PROMPT, data);
            run.reserveModel(estimated, context.responseReserveTokens());
            answer = chatClient.prompt().system(CLASSIFIER_SYS_PROMPT).user(data)
                    .options(DashScopeChatOptions.builder().model(classifierModel).temperature(0.0)
                            .responseFormat(new DashScopeResponseFormat(DashScopeResponseFormat.Type.JSON_OBJECT))
                            .maxToken(context.responseReserveTokens()).build()).call().content();
            TaskPlan parsed = resolveDraftConfirmation(parse(answer), input, taskIndex);
            parsed.validate(coordinator.maximum(), text);
            cache.put(feature, history, text, answer);
            return parsed;
        }
        TaskPlan parsed = resolveDraftConfirmation(parse(answer), input, taskIndex);
        parsed.validate(coordinator.maximum(), text);
        return parsed;
    }

    /** 模型的“确认”只表达继续意愿；未携带报价身份时，现有草稿可补参数或展示报价，不能授权创建。 */
    private TaskPlan resolveDraftConfirmation(TaskPlan plan, ChatParamDTO input, List<ChatTask> index) {
        if (input.getConfirmationId() != null) return plan;
        return new TaskPlan(plan.steps().stream().map(step -> {
            if (step.intent() != ChatIntent.ORDER || step.action() != TaskAction.CONFIRM) return step;
            String target = input.getTaskId() == null ? step.taskId() : input.getTaskId();
            ChatTask draft = index.stream().filter(task -> task.intent() == ChatIntent.ORDER && !task.quarantined()
                    && task.orderId() == null && (target == null || target.equals(task.taskId()))
                    && (task.status() == ChatTask.Status.ACTIVE || task.status() == ChatTask.Status.WAITING_CONFIRMATION))
                    .findFirst().orElse(null);
            // 没有现有草稿时不将一句“确认”扩展成新订单；显式报价确认仍走原来的双重校验。
            if (draft == null) return step;
            log.info("普通确认按草稿阶段继续: taskId={}, status={}", draft.taskId(), draft.status());
            return new TaskPlan.Step(step.intent(), TaskAction.CONTINUE, step.taskId(), step.question(), step.dependsOn());
        }).toList());
    }

    /** 模型结果必须是固定字段的 JSON，非法标签或目标不进入任务执行。 */
    private TaskPlan parse(String answer) {
        if (answer == null || answer.length() > 32768) throw new MailboxException("路由结果无效，请明确本次需求。");
        JsonNode node = jsonTree(answer);
        if (node == null || !node.isObject() || node.size() != 1 || !node.path("steps").isArray()
                || node.path("steps").isEmpty() || node.path("steps").size() > 4) throw new MailboxException("路由计划格式无效。");
        List<TaskPlan.Step> steps = new ArrayList<>();
        try {
            for (JsonNode step : node.path("steps")) {
                if (!step.isObject() || step.size() != 5 || !step.path("intent").isTextual() || !step.path("action").isTextual()
                        || !step.path("question").isTextual() || !step.path("dependsOn").isArray()
                        || step.hasNonNull("taskId") && !step.path("taskId").isTextual()) throw new MailboxException("子任务格式无效。");
                var fields = step.fieldNames();
                while (fields.hasNext()) if (!Set.of("intent", "action", "taskId", "question", "dependsOn").contains(fields.next()))
                    throw new MailboxException("子任务包含未支持的字段。");
                List<Integer> dependencies = new ArrayList<>();
                for (JsonNode dependency : step.path("dependsOn")) {
                    if (!dependency.isIntegralNumber() || !dependency.canConvertToInt()) throw new MailboxException("子任务依赖必须是整数序号。");
                    dependencies.add(dependency.intValue());
                }
                steps.add(new TaskPlan.Step(ChatIntent.parse(step.path("intent").textValue()), TaskAction.valueOf(step.path("action").textValue()),
                        step.hasNonNull("taskId") ? step.path("taskId").textValue() : null, step.path("question").textValue(), dependencies));
            }
            return new TaskPlan(steps);
        } catch (IllegalArgumentException invalid) { throw new MailboxException("任务操作不被支持。"); }
    }

    private JsonNode jsonTree(String body) {
        try { return json.readTree(body); }
        catch (JsonProcessingException invalid) { throw new MailboxException("路由数据格式非法，请明确本次需求。"); }
    }

    private String encode(Object body) {
        try { return json.writeValueAsString(body); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("任务路由数据序列化失败", invalid); }
    }
}
