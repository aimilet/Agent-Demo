/** 持久化 Agent 运行：以代次检查保护输出和检查点，记录工具临界段，并显式通知邮箱真实结束。 */
package com.fancy.taxiagent.agentbase.execution;

import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ToolCallCache;
import com.fancy.taxiagent.agents.AgentStreamSupport;
import com.fancy.taxiagent.config.ChatMailboxProperties;
import com.fancy.taxiagent.agentbase.task.TaskContext;
import com.fancy.taxiagent.agentbase.task.TaskMessages;
import com.fancy.taxiagent.agentbase.task.TaskAssignment;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

@Slf4j
public final class MailboxAgentRun implements AgentRun {
    private final ReentrantLock writes = new ReentrantLock();
    private final ChatMailboxStore store;
    private final ChatMailboxStore.Claim claim;
    private final ChatMailboxProperties properties;
    private final CompletableFuture<ChatMailboxStore.Status> completion = new CompletableFuture<>();
    private final CompletableFuture<Void> settled = new CompletableFuture<>();
    private final StringBuilder messageBuffer = new StringBuilder();
    private final Set<Disposable> subscriptions = new HashSet<>();
    private final Set<String> startedWrites = new HashSet<>();
    private final Set<String> returnedWrites = new HashSet<>();
    private final long startedNanos = System.nanoTime();
    private long lastFlushNanos = startedNanos;
    private volatile boolean critical;
    private volatile boolean uncertainWrite;
    private volatile boolean uncertainCheckpoint;
    private volatile boolean reportedError;
    private int savedSize;
    private int activities;
    private volatile TaskContext task;
    private final List<TaskAgentRun> children = new ArrayList<>();
    private int childCriticalSections;

    public MailboxAgentRun(ChatMailboxStore store, ChatMailboxStore.Claim claim, ChatMailboxProperties properties) {
        this.store = store;
        this.claim = claim;
        this.properties = properties;
    }

    public CompletableFuture<ChatMailboxStore.Status> completion() { return completion; }

    /** 只在绑定事务确实提交后采用任务，回滚不能留下虚假的执行目标。 */
    @Override public void bindTask(TaskContext context) {
        write(() -> {
            if (task != null) throw new IllegalStateException("请求已经绑定任务");
            store.bindTask(claim, context);
            Runnable committed = () -> task = context;
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { if (status == STATUS_COMMITTED) committed.run(); }
                });
            } else committed.run();
        });
    }

    @Override public TaskContext task() {
        if (task == null) throw new IllegalStateException("领域 Agent 尚未绑定任务");
        return task;
    }

    @Override public TaskAssignment assignment() { return null; }
    @Override public boolean hasSharedInput() { return false; }

    @Override public void reserveModel(long input, long output) {
        checkActive();
        store.reserveBudget(claim, input, output, 1, 0, properties.getTotalInputTokens(), properties.getReservedOutputTokens(),
                properties.getMaxModelCalls(), properties.getMaxToolCalls());
    }

    void reserveTool() {
        checkActive();
        store.reserveBudget(claim, 0, 0, 0, 1, properties.getTotalInputTokens(), properties.getReservedOutputTokens(),
                properties.getMaxModelCalls(), properties.getMaxToolCalls());
    }

    /** 计划与子身份由服务端事务绑定，模型的目标提示不能直接写入执行记录。 */
    public void bindChildren(String plan, List<TaskContext> contexts) { store.bindChildren(claim, plan, contexts); }

    /** 原话一次落库并关联各自任务，待确认订单通过工具反馈关联来源，不插断待答调用组。 */
    public Message saveSharedInput(String original, List<TaskContext> contexts, List<String> questions, MessageMemory memory) {
        return guarded(() -> {
            List<Message> saved = memory.save(task().userId(), task().chatId(), List.of(TaskMessages.sharedUser(original, task(), contexts, questions)));
            if (saved == null || saved.size() != 1) throw new IllegalStateException("共享用户消息未完整保存");
            Message source = saved.getFirst();
            store.linkTaskMessages(claim, task(), saved);
            for (int index = 0; index < contexts.size(); index++) {
                TaskContext context = contexts.get(index);
                store.requireChild(claim, index, context);
                if (!context.feedbackRequired()) store.linkTaskMessages(claim, context, saved);
            }
            store.bindInput(claim, com.fancy.taxiagent.agentbase.memory.HistorySource.id(source));
            Runnable committed = () -> savedSize = 1;
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) committed.run();
                        else if (status == STATUS_UNKNOWN) uncertainCheckpoint = true;
                    }
                });
            } else committed.run();
            return source;
        });
    }

    /** 每个子运行持有父活动引用，父终态不会提前回收尚未退出的模型或工具。 */
    public TaskAgentRun child(int index, TaskContext context, TaskAssignment assignment) {
        return withWrites(() -> {
            if (completion.isDone()) throw MailboxException.lost();
            TaskAgentRun child = new TaskAgentRun(this, index, context, assignment);
            synchronized (this) { activities++; }
            children.add(child);
            child.settled().whenComplete((ignored, failure) -> leave());
            return child;
        });
    }

    <T> T childGuarded(int index, TaskContext context, boolean finishing, Supplier<T> work) {
        return withWrites(() -> {
            if (completion.isDone() && !finishing) throw MailboxException.lost();
            return store.guarded(claim, finishing, () -> { store.requireChild(claim, index, context); return work.get(); });
        });
    }
    void startChild(int index, TaskContext context) { checkActive(); store.startChild(claim, index, context); }
    com.fancy.taxiagent.agentbase.task.TaskResult finishChild(int index, TaskContext context, ChatMailboxStore.Status status,
            String reply, long lastMessage, boolean finishing) {
        return store.finishChild(claim, index, context, status, reply, lastMessage, finishing);
    }
    void linkChild(TaskContext context, List<Message> saved) { store.linkTaskMessages(claim, context, saved); }
    void feedbackConsumed() { store.consumeConfirmation(claim); }

    /** 并行工具组共享一个数据库临界段，只有全部实际退出且事实完整才允许解除。 */
    void beginChildCritical() {
        write(() -> {
            if (completion.isDone()) throw MailboxException.lost();
            if (childCriticalSections == 0) store.beginCritical(claim);
            childCriticalSections++;
            critical = true;
        });
    }
    void endChildCritical(boolean safe) {
        write(() -> {
            if (!safe) uncertainWrite = true;
            childCriticalSections--;
            if (childCriticalSections < 0) throw new IllegalStateException("子临界段计数非法");
            if (childCriticalSections == 0) {
                try { store.endCritical(claim, !uncertainWrite); }
                finally { critical = false; settleIfIdle(); }
            }
        });
    }

    /** 协调器是复合请求唯一完成出口，未知业务写结果保持数据库隔离。 */
    public void completeGroup(ChatMailboxStore.Status status, String confirmationId, String failure) {
        if (!completion.isDone()) finish(status, failure, confirmationId, uncertainWrite);
    }

    /** 请求终态与物理回调退出分开，调度器使用后者回收活动槽。 */
    public CompletableFuture<Void> settled() { return settled; }

    /** 同步分类和启动阶段也计入活动范围，超时不能在调用尚未返回时提前回收槽位。 */
    public void invoke(Runnable entry) {
        if (!enter()) return;
        try { checkActive(); entry.run(); }
        finally { leave(); }
    }

    /** 续租与运行期限由独立调度线程检查，不能等待模型产生下一块内容才响应停止。 */
    public void pulse() {
        if (completion.isDone()) return;
        try {
            if (System.nanoTime() - startedNanos >= properties.getRunTimeoutSeconds() * 1_000_000_000L) {
                interrupt("本次执行时间已到，请根据已保存结果继续。");
            } else if (!store.heartbeat(claim, properties.getLeaseSeconds())) {
                interrupt("本次执行已停止，请查看请求状态后继续。");
            }
        } catch (RuntimeException failure) {
            log.warn("会话执行权无法确认: type={}", failure.getClass().getSimpleName());
            interrupt("执行状态暂时无法确认，请查看已保存结果。");
        }
    }

    /** 高频模型块在内存中有界合并，工具/确认事件前和结束时先提交已经收到的文本。 */
    @Override
    public void emit(AgentEvent event) {
        write(() -> {
            if (completion.isDone()) return;
            if ("message".equals(event.type()) && event.payload() instanceof String text) {
                if (text.length() > properties.getEventMaxChars()) throw new MailboxException("模型输出超过事件保存上限。");
                messageBuffer.append(text);
                while (messageBuffer.length() >= properties.getMessageChunkChars()) flushChunk(properties.getMessageChunkChars());
                if (System.nanoTime() - lastFlushNanos >= 100_000_000L) flush();
            } else {
                if ("error".equals(event.type())) reportedError = true;
                flush();
                store.appendEvents(claim, List.of(event), properties.getEventMaxChars());
            }
        });
    }

    /** 正常结束必须在 Agent 的最终检查点之后发生。 */
    @Override
    public void complete() { finish(reportedError ? ChatMailboxStore.Status.FAILED : ChatMailboxStore.Status.COMPLETED, null, null, false); }

    /** 错误只公开受控说明；不能把执行结果不确定的写操作交给下一实例再次派发。 */
    @Override
    public void fail(Throwable failure) {
        String message = critical && uncertainWrite ? "工具执行结果尚未确定，请先核对业务状态。"
                : AgentStreamSupport.publicMessage(failure);
        finish(ChatMailboxStore.Status.FAILED, message, null, children.isEmpty() ? critical && uncertainWrite : critical || uncertainWrite);
    }

    /** 新模型、工具和状态变更都检查活动代次；终态或未知写结果直接停止后续动作。 */
    @Override
    public void checkActive() {
        if (completion.isDone() || uncertainWrite) throw MailboxException.lost();
        store.requireOwner(claim);
    }

    @Override
    public boolean hasQueuedInput() { return !completion.isDone() && store.hasQueuedInput(claim); }

    /** 完整批次已经保存后让出，下一条消息会从最新权威历史重新路由。 */
    @Override
    public boolean yieldIfQueued() {
        if (completion.isDone()) return true;
        if (!hasQueuedInput()) return false;
        emit(AgentEvent.notify("已收到新的消息，接下来根据最新信息处理。"));
        finish(ChatMailboxStore.Status.YIELDED, null, null, false);
        return true;
    }

    /** 短状态写入与代次校验处于同一事务，模型调用不放进这个回调。 */
    @Override
    public <T> T guarded(Supplier<T> work) {
        return withWrites(() -> {
            if (completion.isDone()) throw MailboxException.lost();
            return store.guarded(claim, critical, work);
        });
    }

    /** 每次真实派发前再检查停止状态，区分已开始但未返回的写调用。 */
    @Override
    public ToolCallCache.Result tool(AssistantMessage.ToolCall call, Supplier<ToolCallCache.Result> work) {
        checkActive();
        reserveTool();
        boolean write = !ToolCallCache.isReadOnly(call.name());
        if (write) startedWrites.add(call.id());
        ToolCallCache.Result result = work.get();
        if (write) {
            returnedWrites.add(call.id());
            if (result.data() != null && result.data().startsWith("工具执行失败")) uncertainWrite = true;
        }
        return result;
    }

    /** 工具批次先记录临界段，完成或失败都尝试保存配对事实，然后才允许调度下一条请求。 */
    @Override
    public void critical(List<Message> history, int originalSize, MessageMemory memory, Runnable work) {
        write(() -> {
            checkActive();
            store.beginCritical(claim);
            critical = true;
            startedWrites.clear();
            returnedWrites.clear();
        });
        boolean saved = false;
        try {
            work.run();
            if (!completion.isDone() || critical) checkpoint(history, originalSize, memory);
            saved = true;
            if (uncertainWrite) throw new MailboxException("工具执行结果尚未确定，请先核对业务状态。");
        } catch (RuntimeException | Error failure) {
            uncertainWrite |= !returnedWrites.containsAll(startedWrites);
            repairUnanswered(history, originalSize);
            try {
                checkpoint(history, originalSize, memory);
                saved = true;
            } catch (RuntimeException | Error persistence) {
                log.warn("中断事实保存失败，保留临界段: type={}", persistence.getClass().getSimpleName());
                uncertainWrite = true;
            }
            fail(failure);
            throw failure;
        } finally {
            final boolean safe = saved && !uncertainWrite;
            try { write(() -> store.endCritical(claim, safe)); }
            finally { critical = false; settleIfIdle(); }
        }
    }

    /** 提交完成后才推进保存游标和真实 ID；回滚可重存事实，提交结果未知时禁止自动补写。 */
    @Override
    public void checkpoint(List<Message> history, int originalSize, MessageMemory memory) {
        write(() -> {
            if (uncertainCheckpoint) throw new MailboxException("检查点提交状态尚未确定，请先核对已保存结果。");
            int from = Math.max(originalSize, savedSize);
            int through = history.size();
            if (through <= from) return;
            store.guarded(claim, critical, () -> {
                List<Message> pending = new ArrayList<>(history.subList(from, through));
                if (task != null) pending = pending.stream().map(message -> TaskMessages.tag(message, task)).toList();
                List<Message> saved = memory.save(claim.request().command().userId(), claim.request().command().chatId(), pending);
                if (saved == null || saved.size() != through - from) throw new IllegalStateException("检查点消息未完整保存");
                if (task != null) store.linkTaskMessages(claim, task, saved);
                Runnable committed = () -> {
                    for (int index = from; index < through; index++) history.set(index, saved.get(index - from));
                    savedSize = through;
                };
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            // afterCommit 的缓存更新失败仍可能已提交，必须按真实事务结果避免重复追加。
                            if (status == STATUS_COMMITTED) committed.run();
                            else if (status == STATUS_UNKNOWN) uncertainCheckpoint = true;
                        }
                    });
                } else {
                    committed.run();
                }
                return null;
            });
        });
    }

    /** 确认状态和事件在代次保护下保存后才结束，客户端用本次请求 ID 绑定真实确认。 */
    @Override
    public boolean pauseForConfirmation(AgentEvent event, Runnable saveWaitingState) {
        return withWrites(() -> {
            checkActive();
            boolean paused = store.guarded(claim, critical, () -> {
                if (store.hasQueuedInput(claim)) return false;
                saveWaitingState.run();
                flush();
                store.appendEvents(claim, List.of(event), properties.getEventMaxChars());
                store.finish(claim, ChatMailboxStore.Status.WAITING_CONFIRMATION, null,
                        claim.request().command().requestId(), false);
                return true;
            });
            if (paused) signal(ChatMailboxStore.Status.WAITING_CONFIRMATION);
            return paused;
        });
    }

    @Override
    public boolean isConfirmationResponse() { return task != null && task.feedbackRequired(); }

    @Override
    public void consumeConfirmation() { store.consumeConfirmation(claim); }

    /** 捕获真正的流终止并保留可取消句柄，迟到回调不继续推进旧会话。 */
    @Override
    public void subscribe(Flux<ChatResponse> stream, Consumer<ChatResponse> next, Runnable completed) {
        checkActive();
        Disposable subscription = stream.subscribe(response -> {
            if (!enter()) return;
            try { next.accept(response); }
            catch (RuntimeException failure) { fail(failure); }
            finally { leave(); }
        }, this::fail, () -> {
            if (!enter()) return;
            try { completed.run(); }
            catch (RuntimeException failure) { fail(failure); }
            finally { leave(); }
        });
        write(() -> {
            if (completion.isDone()) subscription.dispose();
            else {
                subscriptions.removeIf(Disposable::isDisposed);
                subscriptions.add(subscription);
            }
        });
    }

    /** 停止可能发生在工具尚未返回时，这时保留临界段，绝不因租约过期启动重叠写操作。 */
    public void interrupt(String reason) {
        write(() -> {
            finish(ChatMailboxStore.Status.INTERRUPTED, critical ? "本次执行中断，操作结果尚未确定，请先核对业务状态。" : reason,
                    null, critical);
        });
    }

    /** 元数据成功提交后通知调度器；存储失败也取消本地生成，由持久化租约处理恢复。 */
    private void finish(ChatMailboxStore.Status status, String reason, String confirmationId, boolean quarantine) {
        write(() -> {
            if (completion.isDone()) return;
            ChatMailboxStore.Status outcome = status;
            String description = reason;
            try {
                flush();
                if (!messageBuffer.isEmpty()) throw new MailboxException("模型输出包含不完整字符，本次文本未完整保存。");
            } catch (RuntimeException failure) {
                outcome = ChatMailboxStore.Status.FAILED;
                description = AgentStreamSupport.publicMessage(failure);
            }
            try {
                store.finish(claim, outcome, description, confirmationId, quarantine);
            } catch (RuntimeException failure) {
                log.warn("执行结束状态保存失败: type={}", failure.getClass().getSimpleName());
                outcome = ChatMailboxStore.Status.INTERRUPTED;
            } finally {
                signal(outcome);
            }
        });
    }

    /** 完成信号只发一次，释放所有模型订阅；它与 Java 启动方法返回没有关系。 */
    private void signal(ChatMailboxStore.Status status) {
        write(() -> {
            if (!completion.complete(status)) return;
            subscriptions.forEach(Disposable::dispose);
            subscriptions.clear();
            children.forEach(TaskAgentRun::stop);
            messageBuffer.setLength(0);
            settleIfIdle();
        });
    }

    /** 活动计数只保护短状态变化，不在回调工作期间持有 Java 锁。 */
    private synchronized boolean enter() {
        if (completion.isDone()) return false;
        activities++;
        return true;
    }

    private void leave() { synchronized (this) { activities--; } settleIfIdle(); }

    private void settleIfIdle() {
        boolean idle;
        synchronized (this) { idle = completion.isDone() && activities == 0 && !critical; }
        if (idle) settled.complete(null);
    }

    private void flush() {
        write(() -> { if (!messageBuffer.isEmpty()) flushChunk(messageBuffer.length());
        });
    }

    /** 避免把 Unicode 代理对切成两个无法独立编码的事件。 */
    private void flushChunk(int count) {
        if (Character.isHighSurrogate(messageBuffer.charAt(count - 1))) count--;
        if (count == 0) return;
        String text = messageBuffer.substring(0, count);
        store.appendEvents(claim, List.of(AgentEvent.message(text)), properties.getEventMaxChars());
        messageBuffer.delete(0, count);
        lastFlushNanos = System.nanoTime();
    }

    /** 中断时补齐本轮尚未回答的调用，不伪造成功或用户确认，也不重放可能有副作用的操作。 */
    private void repairUnanswered(List<Message> history, int originalSize) {
        Set<String> answered = new HashSet<>();
        history.stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .forEach(message -> message.getResponses().forEach(response -> answered.add(response.id())));
        List<ToolResponseMessage.ToolResponse> missing = new ArrayList<>();
        for (Message message : history.subList(Math.min(originalSize, history.size()), history.size())) {
            if (message instanceof AssistantMessage assistant) for (AssistantMessage.ToolCall call : assistant.getToolCalls()) {
                if (answered.add(call.id())) missing.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                        startedWrites.contains(call.id()) ? "调用结果尚需核对，请勿重复执行写操作。" : "本次调用未完成，未获得可使用的结果。"));
            }
        }
        if (!missing.isEmpty()) history.add(ToolResponseMessage.builder().responses(missing).build());
    }

    /** 先取得统一写入口再进入数据库事务，事务内事件可重入；模型和工具 I/O 不占此锁。 */
    private <T> T withWrites(Supplier<T> work) {
        writes.lock();
        try { return work.get(); }
        finally { writes.unlock(); }
    }
    private void write(Runnable work) { withWrites(() -> { work.run(); return null; }); }
}
