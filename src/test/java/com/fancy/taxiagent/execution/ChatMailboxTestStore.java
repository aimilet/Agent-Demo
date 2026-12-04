/** 邮箱测试的共享数据库替身：只替换外部存储，供两个真实调度器与真实 AgentRun 验证执行生命周期。 */
package com.fancy.taxiagent.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.tasks.ChatTaskTestDatabase;
import org.springframework.ai.chat.messages.Message;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.*;
import java.util.function.Supplier;

final class ChatMailboxTestStore implements ChatMailboxStore {
    private static final class Owner {
        String user;
        String worker;
        Row active;
        long epoch;
        long until;
        boolean critical;
        boolean blocked;
    }
    private static final class Row {
        long id;
        Command command;
        Status status = Status.QUEUED;
        String failure;
        long created;
        boolean cancelled;
        boolean consumed;
        TaskContext task;
        String plan;
        long inputMessage;
        long inputTokens;
        long outputTokens;
        int modelCalls;
        int toolCalls;
        List<Child> children = new ArrayList<>();
        int chars;
        List<Event> events = new ArrayList<>();
        Request view() { return new Request(id, command, status, failure, events.size()); }
    }
    private static final class Child {
        final TaskContext context;
        String status = "PLANNED";
        TaskResult result;
        Child(TaskContext context) { this.context = context; }
    }
    private final Map<String, Owner> owners = new LinkedHashMap<>();
    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    final ChatTaskTestDatabase database = new ChatTaskTestDatabase();
    final ChatTaskStore tasks = database.tasks;
    private long now;
    private long sequence;

    synchronized void advance(Duration duration) { now += duration.toMillis(); }
    synchronized boolean blocked(String chatId) { return owners.get(chatId).blocked; }

    @Override public synchronized String canonicalChat(String userId, String chatId) { return chatId.toLowerCase(Locale.ROOT); }

    @Override public synchronized void expirePending(int maxWaitSeconds, int limit) {
        rows.values().stream().filter(row -> row.status == Status.QUEUED && now - row.created >= maxWaitSeconds * 1000L)
                .limit(limit).forEach(row -> terminal(row, Status.FAILED, "等待时间过长，未执行", null));
    }

    @Override public synchronized Optional<Request> find(String userId, String requestId) {
        Row row = rows.get(requestId);
        return row == null || !row.command.userId().equals(userId) ? Optional.empty() : Optional.of(row.view());
    }

    @Override public synchronized Request enqueue(Command command, int capacity) {
        Owner owner = owners.computeIfAbsent(command.chatId(), id -> {
            Owner created = new Owner(); created.user = command.userId(); return created;
        });
        if (!owner.user.equals(command.userId())) throw new MailboxException("无权访问该会话");
        Row existing = rows.get(command.requestId());
        if (existing != null) {
            if (!existing.command.equals(command)) throw new MailboxException("请求 ID 已用于其他内容");
            return existing.view();
        }
        if (owner.blocked) throw new MailboxException("上一条请求的工具结果尚未确定");
        confirmation(command);
        if (queued(command.chatId()).size() >= capacity) throw new MailboxException("该会话待处理消息过多");
        Row row = new Row(); row.id = ++sequence; row.command = command; row.created = now;
        rows.put(command.requestId(), row);
        append(row, List.of(metadata(row, Status.QUEUED, null)), Integer.MAX_VALUE);
        return row.view();
    }

    @Override public synchronized List<String> pendingChats(int limit) {
        return owners.entrySet().stream().filter(entry -> !entry.getValue().blocked
                && (entry.getValue().active == null ? !queued(entry.getKey()).isEmpty() : entry.getValue().until <= now))
                .limit(limit).map(Map.Entry::getKey).toList();
    }

    @Override public synchronized Optional<Claim> claim(String chatId, String worker, int leaseSeconds, int maxWaitSeconds) {
        Owner owner = owners.get(chatId);
        if (owner.blocked || owner.active != null && owner.until > now) return Optional.empty();
        if (owner.active != null) {
            finishChildren(owner.active, Status.INTERRUPTED, owner.critical);
            tasks.requestFinished(owner.user, chatId, taskId(owner.active), Status.INTERRUPTED, owner.critical);
            terminal(owner.active, Status.INTERRUPTED, "执行中断", null);
            if (owner.critical) {
                owner.blocked = true;
                queued(chatId).forEach(row -> terminal(row, Status.FAILED, "工具结果尚未确定，未执行", null));
                return Optional.empty();
            }
            owner.active = null;
        }
        for (Row row : queued(chatId)) {
            if (now - row.created >= maxWaitSeconds * 1000L) {
                terminal(row, Status.FAILED, "等待时间过长，未执行", null); continue;
            }
            try { confirmation(row.command); }
            catch (MailboxException stale) { terminal(row, Status.FAILED, stale.getMessage(), null); continue; }
            owner.active = row; owner.worker = worker; owner.until = now + leaseSeconds * 1000L;
            owner.epoch++; owner.critical = false;
            row.status = Status.RUNNING;
            append(row, List.of(metadata(row, Status.RUNNING, null)), Integer.MAX_VALUE);
            return Optional.of(new Claim(row.view(), worker, owner.epoch));
        }
        return Optional.empty();
    }

    @Override public synchronized boolean heartbeat(Claim claim, int leaseSeconds) {
        Owner owner = owners.get(claim.request().command().chatId());
        if (!matches(owner, claim) || owner.until <= now || owner.blocked || owner.active.cancelled || owner.active.status != Status.RUNNING) return false;
        owner.until = now + leaseSeconds * 1000L;
        return true;
    }

    @Override public synchronized boolean hasQueuedInput(Claim claim) {
        return queued(claim.request().command().chatId()).stream().anyMatch(row -> row.command.kind() != Kind.RESUME);
    }

    @Override public synchronized void requireOwner(Claim claim) { guarded(claim, false, () -> null); }

    @Override public synchronized void bindTask(Claim claim, TaskContext context) {
        guarded(claim, false, () -> {
            Row row = rows.get(claim.request().command().requestId());
            if (row.task != null || !row.command.userId().equals(context.userId())
                    || !row.command.chatId().equals(context.chatId()) || !row.command.requestId().equals(context.requestId()))
                throw new MailboxException("请求任务身份不一致");
            tasks.requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
            row.task = context;
            if (TransactionSynchronizationManager.isSynchronizationActive())
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { if (status == STATUS_ROLLED_BACK) row.task = null; }
                });
            return null;
        });
    }

    @Override public synchronized void linkTaskMessages(Claim claim, TaskContext context, List<Message> saved) {
        guarded(claim, true, () -> { tasks.link(context, saved); return null; });
    }

    /** 子绑定和预算用真实事务回滚回调恢复，避免替身把未提交事实当作成功。 */
    @Override public synchronized void bindChildren(Claim claim, String plan, List<TaskContext> contexts) {
        guarded(claim, false, () -> {
            Row row = rows.get(claim.request().command().requestId());
            if (plan == null || plan.length() > 32768 || contexts.isEmpty() || contexts.size() > 4
                    || contexts.stream().map(TaskContext::taskId).distinct().count() != contexts.size())
                throw new MailboxException("复合任务绑定非法");
            if (row.plan != null) throw new IllegalStateException("请求已保存执行计划");
            for (TaskContext context : contexts) {
                checkIdentity(claim, context);
                tasks.requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
            }
            row.plan = plan;
            row.children = new ArrayList<>(contexts.stream().map(Child::new).toList());
            rollback(() -> { row.plan = null; row.children.clear(); });
            return null;
        });
    }

    @Override public synchronized void bindInput(Claim claim, long messageId) {
        guarded(claim, false, () -> {
            Row row = rows.get(claim.request().command().requestId());
            if (messageId <= 0 || row.inputMessage != 0) throw new IllegalStateException("共享原话来源未完整保存");
            row.inputMessage = messageId;
            rollback(() -> row.inputMessage = 0);
            return null;
        });
    }

    @Override public synchronized void requireChild(Claim claim, int index, TaskContext context) {
        checkIdentity(claim, context);
        Row row = rows.get(claim.request().command().requestId());
        if (index < 0 || index >= row.children.size() || !row.children.get(index).context.equals(context))
            throw new MailboxException("子任务与请求计划不一致");
        tasks.requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
    }

    @Override public synchronized void startChild(Claim claim, int index, TaskContext context) {
        guarded(claim, false, () -> {
            requireChild(claim, index, context);
            Child child = rows.get(claim.request().command().requestId()).children.get(index);
            if (!child.status.equals("PLANNED")) throw new IllegalStateException("子任务已启动或结束");
            child.status = "RUNNING";
            rollback(() -> child.status = "PLANNED");
            return null;
        });
    }

    @Override public synchronized TaskResult finishChild(Claim claim, int index, TaskContext context, Status status,
            String reply, long lastMessageId, boolean finishing) {
        return guarded(claim, finishing, () -> {
            requireChild(claim, index, context);
            Child child = rows.get(claim.request().command().requestId()).children.get(index);
            if (!status.terminal() || reply == null || reply.length() > 32768) throw new MailboxException("子任务结果非法");
            if (!Set.of("PLANNED", "RUNNING").contains(child.status)) throw new MailboxException("子任务已经结束");
            tasks.requestFinished(context.userId(), context.chatId(), context.taskId(), status, false);
            TaskResult result = new TaskResult(index, context.taskId(), context.intent(), status, reply, lastMessageId,
                    tasks.get(context.userId(), context.chatId(), context.taskId()).view());
            String previous = child.status;
            child.status = status.name(); child.result = result;
            rollback(() -> { child.status = previous; child.result = null; });
            return result;
        });
    }

    @Override public synchronized void reserveBudget(Claim claim, long input, long output, int models, int tools,
            long maxInput, long maxOutput, int maxModels, int maxTools) {
        guarded(claim, false, () -> {
            Row row = rows.get(claim.request().command().requestId());
            if (input < 0 || output < 0 || models < 0 || tools < 0) throw new IllegalArgumentException("额度增量非法");
            if (input > maxInput - row.inputTokens || output > maxOutput - row.outputTokens
                    || models > maxModels - row.modelCalls || tools > maxTools - row.toolCalls)
                throw new MailboxException("本次请求的共享调用额度已用完");
            row.inputTokens += input; row.outputTokens += output; row.modelCalls += models; row.toolCalls += tools;
            rollback(() -> { row.inputTokens -= input; row.outputTokens -= output; row.modelCalls -= models; row.toolCalls -= tools; });
            return null;
        });
    }

    @Override public synchronized <T> T guarded(Claim claim, boolean finishing, Supplier<T> work) {
        Owner owner = owners.get(claim.request().command().chatId());
        if (!matches(owner, claim) || (owner.until <= now || owner.blocked) && !(finishing && owner.critical)
                || !finishing && (owner.active.cancelled || owner.active.status != Status.RUNNING)) throw MailboxException.lost();
        Supplier<T> guarded = () -> {
            TaskContext task = owner.active.task;
            if (task != null) tasks.requireBinding(task.userId(), task.chatId(), task.taskId(), task.historyRevision());
            return work.get();
        };
        return TransactionSynchronizationManager.isSynchronizationActive() ? guarded.get()
                : database.transactions.execute(status -> guarded.get());
    }

    @Override public synchronized void beginCritical(Claim claim) {
        guarded(claim, false, () -> { owners.get(claim.request().command().chatId()).critical = true; return null; });
    }

    @Override public synchronized void endCritical(Claim claim, boolean safe) {
        Owner owner = owners.get(claim.request().command().chatId());
        if (!matches(owner, claim) || !safe || !owner.critical) return;
        owner.critical = false;
        tasks.settled(owner.user, claim.request().command().chatId(), taskId(owner.active));
        for (Child child : owner.active.children)
            tasks.settled(owner.user, claim.request().command().chatId(), child.context.taskId());
        if (owner.blocked) {
            owner.blocked = false; owner.active = null;
        }
    }

    @Override public synchronized void consumeConfirmation(Claim claim) {
        guarded(claim, true, () -> {
            Row row = owners.get(claim.request().command().chatId()).active;
            row.consumed = true;
            if (TransactionSynchronizationManager.isSynchronizationActive())
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override public void afterCompletion(int status) { if (status == STATUS_ROLLED_BACK) row.consumed = false; }
                });
            return null;
        });
    }

    @Override public synchronized void appendEvents(Claim claim, List<AgentEvent> events, int maxChars) {
        guarded(claim, true, () -> {
            Row row = rows.get(claim.request().command().requestId());
            if (row.status != Status.RUNNING) throw MailboxException.lost();
            append(row, events, maxChars); return null;
        });
    }

    @Override public synchronized void finish(Claim claim, Status status, String failure, String confirmationId, boolean quarantine) {
        guarded(claim, true, () -> {
            Owner owner = owners.get(claim.request().command().chatId());
            Row row = owner.active;
            if (status == Status.WAITING_CONFIRMATION) {
                if (row.task == null) throw new IllegalStateException("确认请求尚未绑定任务");
                String target = row.children.stream().filter(child -> child.status.equals("WAITING_CONFIRMATION"))
                        .map(child -> child.context.taskId()).findFirst().orElse(taskId(row));
                tasks.validateSubmission(row.command.userId(), row.command.chatId(), target, confirmationId, true);
            }
            finishChildren(row, status, quarantine);
            tasks.requestFinished(row.command.userId(), row.command.chatId(), taskId(row), status, quarantine);
            terminal(row, status, failure, confirmationId);
            if (quarantine) {
                owner.blocked = true; owner.critical = true;
                queued(row.command.chatId()).forEach(pending -> terminal(pending, Status.FAILED, "工具结果尚未确定，未执行", null));
            } else {
                owner.active = null; owner.critical = false;
            }
            return null;
        });
    }

    @Override public synchronized Page page(String userId, String requestId, long after, int limit) {
        Request request = find(userId, requestId).orElseThrow(() -> new MailboxException("无权读取请求"));
        if (after < 0 || after > request.lastEvent()) throw new MailboxException("事件游标非法");
        return new Page(request, rows.get(requestId).events.stream().filter(event -> event.sequence() > after).limit(limit).toList());
    }

    @Override public synchronized void cancel(String userId, String requestId) {
        find(userId, requestId).orElseThrow(() -> new MailboxException("无权操作请求"));
        Row row = rows.get(requestId);
        if (row.status == Status.QUEUED) terminal(row, Status.CANCELLED, "本条消息已取消，未执行", null);
        else if (row.status == Status.RUNNING) row.cancelled = true;
    }

    private List<Row> queued(String chatId) {
        return rows.values().stream().filter(row -> row.command.chatId().equals(chatId) && row.status == Status.QUEUED).toList();
    }

    private boolean matches(Owner owner, Claim claim) {
        return owner != null && owner.active != null && owner.active.id == claim.request().id()
                && owner.epoch == claim.epoch() && Objects.equals(owner.worker, claim.owner());
    }

    private void confirmation(Command command) {
        tasks.validateSubmission(command.userId(), command.chatId(), command.taskId(), command.confirmationId(), command.kind() == Kind.RESUME);
    }

    private String taskId(Row row) {
        return row.task == null ? null : row.task.taskId();
    }

    private void terminal(Row row, Status status, String failure, String confirmation) {
        if (row.status.terminal()) return;
        if (failure != null) append(row, List.of(AgentEvent.error(failure)), Integer.MAX_VALUE);
        if (row.task != null) append(row, List.of(new AgentEvent("task",
                tasks.get(row.command.userId(), row.command.chatId(), row.task.taskId()).view())), Integer.MAX_VALUE);
        for (int index = 0; index < row.children.size(); index++) {
            Child child = row.children.get(index);
            Map<String, Object> task = tasks.get(row.command.userId(), row.command.chatId(), child.context.taskId()).view();
            append(row, List.of(new AgentEvent("task", task)), Integer.MAX_VALUE);
            if (child.result != null) append(row, List.of(new AgentEvent("task_run", new TaskResult(index,
                    child.context.taskId(), child.context.intent(), Status.valueOf(child.status), child.result.reply(),
                    child.result.lastMessageId(), task))), Integer.MAX_VALUE);
            else append(row, List.of(new AgentEvent("task_run", Map.of("nodeIndex", index, "taskId", child.context.taskId(),
                    "intent", child.context.intent().name(), "status", child.status, "task", task))), Integer.MAX_VALUE);
        }
        append(row, List.of(metadata(row, status, confirmation)), Integer.MAX_VALUE);
        row.status = status; row.failure = failure;
    }

    private void finishChildren(Row row, Status status, boolean quarantine) {
        for (Child child : row.children) {
            if (Set.of("PLANNED", "RUNNING").contains(child.status)) {
                if (status == Status.COMPLETED || status == Status.WAITING_CONFIRMATION)
                    throw new IllegalStateException("子任务尚未结束，父请求不能完成");
                child.status = "INTERRUPTED";
            }
            if (quarantine) tasks.requestFinished(row.command.userId(), row.command.chatId(), child.context.taskId(), status, true);
        }
    }

    private void checkIdentity(Claim claim, TaskContext context) {
        Command command = claim.request().command();
        if (!command.userId().equals(context.userId()) || !command.chatId().equals(context.chatId())
                || !command.requestId().equals(context.requestId())) throw new MailboxException("任务绑定与请求身份不一致");
    }

    private void rollback(Runnable restore) {
        if (TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) synchronized (ChatMailboxTestStore.this) { restore.run(); }
                }
            });
    }

    private AgentEvent metadata(Row row, Status status, String confirmation) {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("requestId", row.command.requestId()); values.put("status", status.name());
        if (confirmation != null) values.put("confirmationId", confirmation);
        return new AgentEvent("request", values);
    }

    private void append(Row row, List<AgentEvent> events, int maxChars) {
        for (AgentEvent event : events) {
            int chars;
            try { chars = json.writeValueAsString(event).length(); }
            catch (Exception failure) { throw new IllegalStateException(failure); }
            if ((long) row.chars + chars > maxChars) throw new MailboxException("事件保存额度用完");
            row.events.add(new Event(row.events.size() + 1L, event)); row.chars += chars;
        }
    }
}
