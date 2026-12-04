/** 专家子运行：独立历史游标、工具事实和输出缓冲，继承父请求代次/取消/额度，绝不结束父请求。 */
package com.fancy.taxiagent.agentbase.execution;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agents.AgentStreamSupport;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Slf4j
public final class TaskAgentRun implements AgentRun {
    private final MailboxAgentRun parent;
    private final int index;
    private final TaskContext context;
    private volatile TaskAssignment assignment;
    private final AtomicBoolean finished = new AtomicBoolean();
    private final CompletableFuture<TaskResult> completion = new CompletableFuture<>();
    private final CompletableFuture<Void> settled = new CompletableFuture<>();
    private final Set<Disposable> subscriptions = new HashSet<>();
    private final Set<String> startedWrites = new HashSet<>();
    private final Set<String> returnedWrites = new HashSet<>();
    private final StringBuilder reply = new StringBuilder();
    private volatile boolean critical;
    private volatile boolean uncertainWrite;
    private volatile boolean uncertainCheckpoint;
    private boolean failedTool;
    private boolean queried;
    private boolean queryUnresolved;
    private int activities;
    private int savedSize;
    private long lastMessageId;

    TaskAgentRun(MailboxAgentRun parent, int index, TaskContext context, TaskAssignment assignment) {
        this.parent = parent; this.index = index; this.context = context; this.assignment = assignment;
        this.lastMessageId = context.feedbackRequired() ? 0 : assignment.sourceMessageId();
    }
    @Override public TaskContext task() { return context; }
    @Override public TaskAssignment assignment() { return assignment; }
    @Override public boolean hasSharedInput() { return !context.feedbackRequired(); }
    @Override public void bindTask(TaskContext other) { throw new IllegalStateException("子任务不能更换已绑定的任务"); }
    @Override public void reserveModel(long input, long output) { checkActive(); parent.reserveModel(input, output); }
    public CompletableFuture<TaskResult> completion() { return completion; }
    public CompletableFuture<Void> settled() { return settled; }
    /** 草稿直读由服务器验证的任务存储提供，等价于本子任务取得实际只读证据。 */
    public void authoritativeQuery() { checkActive(); queried = true; }
    /** 澄清答复可以完成咨询，但业务写依赖必须取得真实且成功的查询事实。 */
    public boolean hasQueryEvidence() { return queried && !failedTool && !queryUnresolved; }
    /** 取得候选资料但没有对应条款时，允许说明检索结果，不能让后续业务写以此为已满足条件。 */
    public void unresolvedQuery() { checkActive(); queryUnresolved = true; }

    /** 排队启动也持有活动引用，取消不能靠提前回收槽位积累无限待启动子工作。 */
    public void dispatch(Runnable entry, Executor executor) {
        if (!enter()) return;
        try {
            executor.execute(() -> { try { invoke(entry); } finally { leave(); } });
        } catch (RuntimeException rejected) {
            fail(rejected);
            leave();
        }
    }

    /** 只有依赖已经结束才分配结果；结果只作为模型只读数据，不能生成创建权限。 */
    public void dependencies(List<TaskResult> results) { assignment = new TaskAssignment(assignment.question(), assignment.sourceMessageId(), results); }

    /** 同步上下文读取和异步启动也计入物理活动范围。 */
    public void invoke(Runnable entry) {
        if (!enter()) return;
        try {
            parent.startChild(index, context);
            parent.emit(new AgentEvent("task_run", Map.of("nodeIndex", index, "taskId", context.taskId(), "intent", context.intent().name(), "status", "RUNNING")));
            entry.run();
        } catch (RuntimeException failure) { fail(failure); }
        finally { leave(); }
    }

    /** 子文本私有保存，协调器按计划顺序一次汇总，避免并行 token 混成一段回复。 */
    @Override public void emit(AgentEvent event) {
        if (finished.get()) return;
        if ("message".equals(event.type()) && event.payload() instanceof String text) {
            if (reply.length() + text.length() > 32768) throw new ContextLimitException("专家回复超过本次结果长度上限。");
            reply.append(text);
        } else if ("error".equals(event.type())) {
            failedTool = true;
        } else if ("tool_start".equals(event.type())) {
            parent.emit(AgentEvent.tool("[" + context.intent().displayName() + "] " + event.payload()));
        } else parent.emit(event);
    }

    @Override public void complete() {
        boolean requiresEvidence = Set.of(ChatIntent.WEATHER, ChatIntent.RULES, ChatIntent.ORDER_QUERY).contains(context.intent());
        if (failedTool || requiresEvidence && !queried) finish(ChatMailboxStore.Status.FAILED, "未取得本子任务所需的实际查询结果。");
        else finish(ChatMailboxStore.Status.COMPLETED, reply.toString());
    }
    @Override public void fail(Throwable failure) { finish(ChatMailboxStore.Status.FAILED, AgentStreamSupport.publicMessage(failure)); }
    public void skip(String reason) { finish(ChatMailboxStore.Status.FAILED, reason); }

    private void finish(ChatMailboxStore.Status status, String text) {
        if (!finished.compareAndSet(false, true)) return;
        TaskResult result;
        try {
            result = parent.finishChild(index, context, status, text, lastMessageId, critical);
            parent.emit(new AgentEvent("task_run", result));
        } catch (RuntimeException failure) {
            completion.completeExceptionally(failure);
            closeSubscriptions(); settleIfIdle();
            return;
        }
        completion.complete(result);
        closeSubscriptions();
        settleIfIdle();
    }

    @Override public void checkActive() {
        if (finished.get() || uncertainWrite) throw MailboxException.lost();
        parent.childGuarded(index, context, false, () -> null);
    }
    @Override public boolean hasQueuedInput() { return !finished.get() && parent.hasQueuedInput(); }
    @Override public boolean yieldIfQueued() {
        if (finished.get()) return true;
        if (!hasQueuedInput()) return false;
        finish(ChatMailboxStore.Status.YIELDED, "已收到新的消息，本子任务在完整检查点后让出。");
        return true;
    }
    @Override public <T> T guarded(Supplier<T> work) {
        return parent.childGuarded(index, context, critical, work);
    }

    /** 写工具事实和查询证据属于各自子运行，共享父额度但不共享去重或授权状态。 */
    @Override public ToolCallCache.Result tool(AssistantMessage.ToolCall call, Supplier<ToolCallCache.Result> work) {
        checkActive(); parent.reserveTool();
        boolean write = !ToolCallCache.isReadOnly(call.name());
        if (write) startedWrites.add(call.id());
        ToolCallCache.Result result = work.get();
        if (write) {
            returnedWrites.add(call.id());
            if (result.data() != null && result.data().startsWith("工具执行失败")) uncertainWrite = true;
        }
        boolean valid = usableData(call.name(), result.data());
        if (!valid) failedTool = true;
        if (valid && evidence(call.name())) queried = true;
        return result;
    }

    /** 现有工具沿用字符串协议，已审查的失败/空结果必须与可用于依赖的实际查询事实区分。 */
    private boolean usableData(String name, String data) {
        if (data == null) return false;
        String text = data.trim();
        if (text.isEmpty() || Set.of("null", "[]", "{}").contains(text)) return false;
        if (List.of("工具执行失败", "工具未能获取", "Unknown tool", "工具参数", "未取得", "未知错误", "未搜索到",
                "未找到相关", "本轮没有明确", "知识库暂时不可用").stream().anyMatch(text::startsWith)) return false;
        if (Set.of("searchOrderById", "searchOrdersByCount", "searchOrdersByTime").contains(name))
            return !text.contains("未查询到订单") && !text.startsWith("开始时间或结束时间为空")
                    && !text.startsWith("结束时间不能早于") && !text.startsWith("用户ID不合法");
        if (Set.of("estimatePrice", "estimateBufferTime").contains(name)) return !text.startsWith("暂时无法");
        return true;
    }

    private boolean evidence(String name) {
        return switch (context.intent()) {
            case WEATHER -> Set.of("getWeatherByLatLon", "get3dayWeatherForecastByLatLon", "getRain2hForecastByLatLon",
                    "getWeatherAlertsByLatLon", "getAirQualityByLatLon").contains(name);
            case RULES -> "searchKnowledgeBase".equals(name);
            case ORDER_QUERY -> Set.of("getTaskFacts", "searchOrderById", "searchOrdersByCount", "searchOrdersByTime").contains(name);
            case DAILY -> context.readOnly() && ToolCallCache.isReadOnly(name) && !"getToolResponse".equals(name);
            default -> true;
        };
    }

    /** 每个子工具组保护自己的配对事实，所有组都退出后父运行才能结束临界段。 */
    @Override public void critical(List<Message> history, int original, MessageMemory memory, Runnable work) {
        checkActive(); parent.beginChildCritical();
        critical = true; startedWrites.clear(); returnedWrites.clear();
        boolean saved = false;
        try {
            work.run();
            checkpoint(history, original, memory); saved = true;
            if (uncertainWrite) throw new MailboxException("工具执行结果尚未确定，请核对业务状态。");
        } catch (RuntimeException | Error failure) {
            uncertainWrite |= !returnedWrites.containsAll(startedWrites);
            repair(history, original);
            try { checkpoint(history, original, memory); saved = true; }
            catch (RuntimeException | Error persistence) {
                uncertainWrite = true;
                log.warn("子任务中断事实未保存，保留隔离: type={}", persistence.getClass().getSimpleName());
            }
            fail(failure);
            throw failure;
        } finally {
            try { parent.endChildCritical(saved && !uncertainWrite); }
            finally { critical = false; settleIfIdle(); }
        }
    }

    /** 独立保存游标参与真实事务回调，回滚不跳过反馈，UNKNOWN 不自动补写。 */
    @Override public void checkpoint(List<Message> history, int original, MessageMemory memory) {
        if (uncertainCheckpoint) throw new MailboxException("子任务检查点提交状态未知。");
        int from = Math.max(original, savedSize), through = history.size();
        if (through <= from) return;
        parent.childGuarded(index, context, critical, () -> {
            List<Message> pending = history.subList(from, through).stream().map(message -> {
                Message tagged = TaskMessages.tag(message, context);
                Map<String, Object> metadata = new HashMap<>(tagged.getMetadata());
                metadata.put(TaskMessages.INTERNAL_CHILD, true);
                if (Boolean.TRUE.equals(metadata.get("userFeedback"))) metadata.put(TaskMessages.SOURCE_MESSAGE, assignment.sourceMessageId());
                if (tagged instanceof AssistantMessage assistant) return (Message) AssistantMessage.builder().content(assistant.getText())
                        .properties(metadata).toolCalls(assistant.getToolCalls()).build();
                if (tagged instanceof ToolResponseMessage tool) return (Message) ToolResponseMessage.builder().responses(tool.getResponses()).metadata(metadata).build();
                return tagged;
            }).toList();
            List<Message> saved = memory.save(context.userId(), context.chatId(), pending);
            if (saved == null || saved.size() != through - from) throw new IllegalStateException("子任务检查点未完整保存");
            parent.linkChild(context, saved);
            Runnable committed = () -> {
                for (int index = from; index < through; index++) history.set(index, saved.get(index - from));
                savedSize = through;
                lastMessageId = HistorySource.id(saved.getLast());
            };
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) committed.run();
                        else if (status == STATUS_UNKNOWN) uncertainCheckpoint = true;
                    }
                });
            } else committed.run();
            return null;
        });
    }

    @Override public boolean pauseForConfirmation(AgentEvent event, Runnable save) {
        checkActive();
        boolean paused = guarded(() -> {
            if (parent.hasQueuedInput()) return false;
            save.run();
            parent.emit(event);
            return true;
        });
        if (paused) finish(ChatMailboxStore.Status.WAITING_CONFIRMATION, "订单报价已准备，请核对确认卡片后明确确认。");
        return paused;
    }
    @Override public boolean isConfirmationResponse() { return context.feedbackRequired(); }
    @Override public void consumeConfirmation() { parent.feedbackConsumed(); }

    @Override public void subscribe(Flux<ChatResponse> stream, Consumer<ChatResponse> next, Runnable done) {
        checkActive();
        Disposable subscription = stream.subscribe(response -> {
            if (!enter()) return;
            try { next.accept(response); }
            catch (RuntimeException failure) { fail(failure); }
            finally { leave(); }
        }, this::fail, () -> {
            if (!enter()) return;
            try { done.run(); }
            catch (RuntimeException failure) { fail(failure); }
            finally { leave(); }
        });
        synchronized (subscriptions) {
            if (finished.get()) subscription.dispose();
            else { subscriptions.removeIf(Disposable::isDisposed); subscriptions.add(subscription); }
        }
    }

    /** 取消只停止后续派发，已进入的工具和回调真正退出后才释放父活动引用。 */
    void stop() {
        if (finished.compareAndSet(false, true)) completion.completeExceptionally(MailboxException.lost());
        closeSubscriptions(); settleIfIdle();
    }
    private void closeSubscriptions() {
        List<Disposable> snapshot;
        synchronized (subscriptions) { snapshot = List.copyOf(subscriptions); subscriptions.clear(); }
        snapshot.forEach(Disposable::dispose);
    }
    private synchronized boolean enter() { if (finished.get()) return false; activities++; return true; }
    private void leave() { synchronized (this) { activities--; } settleIfIdle(); }
    private void settleIfIdle() {
        boolean idle;
        synchronized (this) { idle = finished.get() && activities == 0 && !critical; }
        if (idle) settled.complete(null);
    }

    /** 只补齐本组未答调用，不把历史同 ID 的旧报价响应当成当前调用结果。 */
    private void repair(List<Message> history, int original) {
        Map<String, String> pending = new LinkedHashMap<>();
        for (Message message : history.subList(Math.min(original, history.size()), history.size())) {
            if (message instanceof AssistantMessage assistant) assistant.getToolCalls().forEach(call -> pending.put(call.id(), call.name()));
            if (message instanceof ToolResponseMessage tool) tool.getResponses().forEach(response -> pending.remove(response.id()));
        }
        if (!pending.isEmpty()) history.add(ToolResponseMessage.builder().responses(pending.entrySet().stream().map(entry ->
                new ToolResponseMessage.ToolResponse(entry.getKey(), entry.getValue(), startedWrites.contains(entry.getKey())
                        ? "调用结果尚需核对，请勿重复执行写操作。" : "本次调用未执行完毕。")).toList()).build());
    }
}
