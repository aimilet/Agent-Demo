/** MySQL 邮箱实现：短事务按会话领取执行权和提交事件，工具临界段失联时暂停接管，避免重放副作用。 */
package com.fancy.taxiagent.agentbase.execution;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.agentbase.task.ChatTaskStore;
import com.fancy.taxiagent.agentbase.task.TaskContext;
import com.fancy.taxiagent.agentbase.task.TaskResult;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

@Service
public class MySqlChatMailboxStore implements ChatMailboxStore, InitializingBean {
    private static final String REQUEST_COLUMNS = "id,request_key,chat_id,user_id,prompt,kind,confirmation_id,task_hint_id,intent_hint,status,failure,event_seq";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final ChatTaskStore tasks;
    private record Owner(String userId, Long activeId, String owner, long epoch, boolean live,
                         boolean critical, boolean blocked) {}

    public MySqlChatMailboxStore(DataSource dataSource, PlatformTransactionManager transactionManager, ObjectMapper json, ChatTaskStore tasks) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transactions = new TransactionTemplate(transactionManager);
        this.json = json.copy().deactivateDefaultTyping();
        this.tasks = tasks;
    }

    /** 缺少迁移时在启动阶段失败，不在每次轮询中持续报错或退回不安全的本地队列。 */
    @Override
    public void afterPropertiesSet() {
        jdbc.queryForList("SELECT chat_id,user_id FROM sys_chat LIMIT 0");
        jdbc.queryForList("SELECT chat_id,epoch,critical_section,blocked FROM sys_chat_mailbox LIMIT 0");
        jdbc.queryForList("SELECT " + REQUEST_COLUMNS + " FROM sys_chat_mailbox_request LIMIT 0");
        jdbc.queryForList("SELECT resolved_task_id,resolved_intent,task_history_revision FROM sys_chat_mailbox_request LIMIT 0");
        jdbc.queryForList("SELECT request_id,sequence_no,event_json FROM sys_chat_mailbox_event LIMIT 0");
        jdbc.queryForList("SELECT plan_json,input_message_id,model_calls,tool_calls,input_tokens,reserved_output_tokens FROM sys_chat_mailbox_request LIMIT 0");
        jdbc.queryForList("SELECT request_id,node_index,task_id,intent,history_revision,status,result_json FROM sys_chat_mailbox_task_run LIMIT 0");
    }

    /** 现有会话使用权威记录中的 ID，新会话统一小写，防止大小写别名分裂 Redis 状态与执行权。 */
    @Override
    public String canonicalChat(String userId, String chatId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT chat_id,user_id FROM sys_chat WHERE chat_id=? LIMIT 2", chatId);
        String normalized = chatId.toLowerCase(java.util.Locale.ROOT);
        if (rows.isEmpty() && !normalized.equals(chatId))
            rows = jdbc.queryForList("SELECT chat_id,user_id FROM sys_chat WHERE chat_id=? LIMIT 2", normalized);
        if (rows.size() > 1) throw new MailboxException("会话身份不唯一，请重新建立会话。");
        if (rows.isEmpty()) return normalized;
        if (!userId.equals(String.valueOf(rows.getFirst().get("user_id")))) throw new MailboxException("无权访问该会话。");
        return String.valueOf(rows.getFirst().get("chat_id"));
    }

    /** 请求身份按用户隔离，不能借重连接口读取其他用户的事件。 */
    @Override
    public Optional<Request> find(String userId, String requestId) {
        return jdbc.query("SELECT " + REQUEST_COLUMNS + " FROM sys_chat_mailbox_request WHERE request_key=? AND user_id=?",
                this::request, requestId, userId).stream().findFirst();
    }

    /** 会话行锁同时保护入队顺序、容量和确认版本；重复请求必须具有完全相同的内容。 */
    @Override
    public Request enqueue(Command submitted, int capacity) {
        String canonical = canonicalChat(submitted.userId(), submitted.chatId());
        Command command = new Command(submitted.requestId(), canonical, submitted.userId(), submitted.prompt(),
                submitted.kind(), submitted.confirmationId(), submitted.taskId(), submitted.intentHint());
        try {
            return transactions.execute(tx -> {
                jdbc.update("INSERT IGNORE INTO sys_chat_mailbox(chat_id,user_id) VALUES(?,?)", command.chatId(), command.userId());
                Owner owner = owner(command.chatId());
                if (!command.userId().equals(owner.userId())) throw new MailboxException("无权访问该会话");
                Optional<Request> existing = find(command.userId(), command.requestId());
                if (existing.isPresent()) return same(existing.get(), command);
                if (owner.blocked()) throw new MailboxException("上一条请求的工具结果尚未确定，请先核对业务状态。");
                checkConfirmation(command);
                Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_chat_mailbox_request WHERE chat_id=? AND status='QUEUED'",
                        Integer.class, command.chatId());
                if (count != null && count >= capacity) throw new MailboxException("该会话待处理消息过多，请稍后再发送。");
                jdbc.update("INSERT INTO sys_chat_mailbox_request(request_key,chat_id,user_id,prompt,kind,confirmation_id,task_hint_id,intent_hint,status) "
                                + "VALUES(?,?,?,?,?,?,?,?,'QUEUED')", command.requestId(), command.chatId(), command.userId(),
                        command.prompt(), command.kind().name(), command.confirmationId(), command.taskId(), command.intentHint());
                Request saved = find(command.userId(), command.requestId()).orElseThrow();
                append(saved.id(), List.of(metadata(saved.command().requestId(), Status.QUEUED, null)), Integer.MAX_VALUE);
                return find(command.userId(), command.requestId()).orElseThrow();
            });
        } catch (DuplicateKeyException conflict) {
            return find(command.userId(), command.requestId()).map(row -> same(row, command))
                    .orElseThrow(() -> new MailboxException("请求 ID 已被使用，请使用新的请求 ID。"));
        }
    }

    /** 即使活动槽被慢工具占满，过期的排队请求也要独立结束，不能等领取时才发现超时。 */
    @Override
    public void expirePending(int maxWaitSeconds, int limit) {
        List<Map<String, Object>> expired = jdbc.queryForList("SELECT id,chat_id FROM sys_chat_mailbox_request WHERE status='QUEUED' "
                + "AND created_at<=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)) ORDER BY id LIMIT ?", -maxWaitSeconds, limit);
        for (Map<String, Object> row : expired) transactions.executeWithoutResult(tx -> {
            owner(String.valueOf(row.get("chat_id")));
            long id = ((Number) row.get("id")).longValue();
            Integer stillExpired = jdbc.queryForObject("SELECT COUNT(*) FROM sys_chat_mailbox_request WHERE id=? AND status='QUEUED' "
                    + "AND created_at<=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6))", Integer.class, id, -maxWaitSeconds);
            if (stillExpired != null && stillExpired == 1) terminal(id, Status.FAILED, "消息等待时间过长，本条消息未执行，请重新发送。", null);
        });
    }

    /** 只枚举可领取或需要处理租约失效的会话，活动健康会话不参与反复争抢。 */
    @Override
    public List<String> pendingChats(int limit) {
        return jdbc.queryForList("SELECT m.chat_id FROM sys_chat_mailbox m WHERE m.blocked=0 AND "
                + "((m.active_request_id IS NULL AND EXISTS(SELECT 1 FROM sys_chat_mailbox_request r "
                + "WHERE r.chat_id=m.chat_id AND r.status='QUEUED')) OR (m.active_request_id IS NOT NULL "
                + "AND (m.lease_until IS NULL OR m.lease_until<=CURRENT_TIMESTAMP(6)))) ORDER BY m.updated_at LIMIT ?",
                String.class, limit);
    }

    /** 先处理过期活动段，再按入队 ID 领取；已开始请求不自动重放，工具失联会隔离整个会话。 */
    @Override
    public Optional<Claim> claim(String chatId, String worker, int leaseSeconds, int maxWaitSeconds) {
        return transactions.execute(tx -> {
            Owner owner = owner(chatId);
            if (owner.blocked() || owner.activeId() != null && owner.live()) return Optional.empty();
            if (owner.activeId() != null) {
                Map<String, Object> previous = binding(owner.activeId());
                finishChildren(owner.activeId(), owner.userId(), chatId, Status.INTERRUPTED, owner.critical());
                tasks.requestFinished(owner.userId(), chatId, taskId(previous), Status.INTERRUPTED, owner.critical());
                terminal(owner.activeId(), Status.INTERRUPTED, "上一条请求执行中断，请依据已保存结果继续。", null);
                if (owner.critical()) {
                    jdbc.update("UPDATE sys_chat_mailbox SET blocked=1 WHERE chat_id=?", chatId);
                    failQueued(chatId, "上一条请求的工具结果尚未确定，本条消息未执行。");
                    return Optional.empty();
                }
                jdbc.update("UPDATE sys_chat_mailbox SET active_request_id=NULL,owner_key=NULL,lease_until=NULL WHERE chat_id=?", chatId);
                owner = owner(chatId);
            }
            // 一次事务最多处理 64 个失效队头，避免异常积压长时间占住会话行。
            for (int attempt = 0; attempt < 64; attempt++) {
                List<Request> rows = jdbc.query("SELECT " + REQUEST_COLUMNS + " FROM sys_chat_mailbox_request "
                        + "WHERE chat_id=? AND status='QUEUED' ORDER BY id LIMIT 1", this::request, chatId);
                if (rows.isEmpty()) return Optional.empty();
                Request request = rows.getFirst();
                Boolean expired = jdbc.queryForObject("SELECT created_at<=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)) "
                        + "FROM sys_chat_mailbox_request WHERE id=?", Boolean.class, -maxWaitSeconds, request.id());
                if (Boolean.TRUE.equals(expired)) {
                    terminal(request.id(), Status.FAILED, "消息等待时间过长，本条消息未执行，请重新发送。", null);
                    continue;
                }
                try {
                    checkConfirmation(request.command());
                } catch (MailboxException stale) {
                    terminal(request.id(), Status.FAILED, stale.getMessage(), null);
                    continue;
                }
                long epoch = owner.epoch() + 1;
                jdbc.update("UPDATE sys_chat_mailbox SET active_request_id=?,owner_key=?,epoch=?,"
                                + "lease_until=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),critical_section=0 WHERE chat_id=?",
                        request.id(), worker, epoch, leaseSeconds, chatId);
                jdbc.update("UPDATE sys_chat_mailbox_request SET status='RUNNING',started_at=CURRENT_TIMESTAMP(6) WHERE id=?", request.id());
                append(request.id(), List.of(metadata(request.command().requestId(), Status.RUNNING, null)), Integer.MAX_VALUE);
                Request active = find(request.command().userId(), request.command().requestId()).orElseThrow();
                return Optional.of(new Claim(active, worker, epoch));
            }
            return Optional.empty();
        });
    }

    /** 续期只认当前代次、未失效租约和未取消请求，不允许旧实例重新激活执行权。 */
    @Override
    public boolean heartbeat(Claim claim, int leaseSeconds) {
        return jdbc.update("UPDATE sys_chat_mailbox m SET lease_until=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)) "
                + "WHERE chat_id=? AND active_request_id=? AND owner_key=? AND epoch=? AND blocked=0 "
                + "AND lease_until>CURRENT_TIMESTAMP(6) AND EXISTS(SELECT 1 FROM sys_chat_mailbox_request r "
                + "WHERE r.id=m.active_request_id AND r.status='RUNNING' AND r.cancel_requested=0)", leaseSeconds,
                claim.request().command().chatId(), claim.request().id(), claim.owner(), claim.epoch()) == 1;
    }

    /** 补充消息在模型与完整工具批次的边界触发让出，确认请求不会被当成普通修正。 */
    @Override
    public boolean hasQueuedInput(Claim claim) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM sys_chat_mailbox_request WHERE chat_id=? "
                + "AND status='QUEUED' AND kind<>'RESUME'", Integer.class, claim.request().command().chatId());
        return count != null && count > 0;
    }

    /** 活动检查使用数据库时钟，避免实例时钟差使旧代次继续派发工具。 */
    @Override
    public void requireOwner(Claim claim) { guarded(claim, false, () -> null); }

    /** 绑定实际任务与历史版本，模型和前端的目标身份都经任务存储验证。 */
    @Override public void bindTask(Claim claim, TaskContext context) {
        guarded(claim, false, () -> {
            if (!claim.request().command().userId().equals(context.userId()) || !claim.request().command().chatId().equals(context.chatId())
                    || !claim.request().command().requestId().equals(context.requestId()))
                throw new MailboxException("任务绑定与请求身份不一致。");
            tasks.requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
            if (jdbc.update("UPDATE sys_chat_mailbox_request SET resolved_task_id=?,resolved_intent=?,task_history_revision=? WHERE id=? AND resolved_task_id IS NULL",
                    context.taskId(), context.intent().name(), context.historyRevision(), claim.request().id()) != 1)
                throw new IllegalStateException("请求已经绑定任务");
            return null;
        });
    }

    /** 任务关联在聊天记录检查点的同一个所有者事务内写入。 */
    @Override public void linkTaskMessages(Claim claim, TaskContext context, List<Message> saved) {
        guarded(claim, true, () -> { tasks.link(context, saved); return null; });
    }

    /** 计划和子任务绑定一起保存，任何非法目标都使整个绑定事务回滚。 */
    @Override public void bindChildren(Claim claim, String plan, List<TaskContext> contexts) {
        guarded(claim, false, () -> {
            if (contexts.isEmpty() || contexts.size() > 4 || contexts.stream().map(TaskContext::taskId).distinct().count() != contexts.size()
                    || plan == null || plan.length() > 32768) throw new MailboxException("复合任务绑定非法。");
            if (jdbc.update("UPDATE sys_chat_mailbox_request SET plan_json=? WHERE id=? AND plan_json IS NULL", plan, claim.request().id()) != 1)
                throw new IllegalStateException("请求已保存执行计划");
            for (int index = 0; index < contexts.size(); index++) {
                TaskContext context = contexts.get(index);
                checkIdentity(claim, context);
                tasks.requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
                jdbc.update("INSERT INTO sys_chat_mailbox_task_run(request_id,node_index,task_id,intent,history_revision) VALUES(?,?,?,?,?)",
                        claim.request().id(), index, context.taskId(), context.intent().name(), context.historyRevision());
            }
            return null;
        });
    }

    @Override public void bindInput(Claim claim, long messageId) {
        guarded(claim, false, () -> {
            if (messageId <= 0 || jdbc.update("UPDATE sys_chat_mailbox_request SET input_message_id=? WHERE id=? AND input_message_id IS NULL",
                    messageId, claim.request().id()) != 1) throw new IllegalStateException("共享原话来源未完整保存");
            return null;
        });
    }

    /** 子运行的身份由计划绑定记录核对，不能仅凭一个模型提供的 taskId 写入。 */
    @Override public void requireChild(Claim claim, int index, TaskContext context) {
        checkIdentity(claim, context);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT task_id,intent,history_revision FROM sys_chat_mailbox_task_run WHERE request_id=? AND node_index=?",
                claim.request().id(), index);
        if (rows.size() != 1 || !context.taskId().equals(rows.getFirst().get("task_id"))
                || !context.intent().name().equals(rows.getFirst().get("intent"))
                || context.historyRevision() != ((Number) rows.getFirst().get("history_revision")).longValue())
            throw new MailboxException("子任务与请求计划不一致。");
        tasks.requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
    }

    @Override public void startChild(Claim claim, int index, TaskContext context) {
        guarded(claim, false, () -> {
            requireChild(claim, index, context);
            if (jdbc.update("UPDATE sys_chat_mailbox_task_run SET status='RUNNING' WHERE request_id=? AND node_index=? AND status='PLANNED'",
                    claim.request().id(), index) != 1) throw new IllegalStateException("子任务已启动或结束");
            return null;
        });
    }

    /** 结果包含真实业务引用，先提交子运行结果再通知协调器，不提前完成父请求。 */
    @Override public TaskResult finishChild(Claim claim, int index, TaskContext context, Status status, String reply, long lastMessageId, boolean finishing) {
        return guarded(claim, finishing, () -> {
            requireChild(claim, index, context);
            if (!status.terminal() || reply == null || reply.length() > 32768) throw new MailboxException("子任务结果非法。");
            tasks.requestFinished(context.userId(), context.chatId(), context.taskId(), status, false);
            TaskResult result = new TaskResult(index, context.taskId(), context.intent(), status, reply, lastMessageId,
                    tasks.get(context.userId(), context.chatId(), context.taskId()).view());
            String body;
            try { body = json.writeValueAsString(result); }
            catch (JsonProcessingException invalid) { throw new IllegalStateException("子任务结果序列化失败", invalid); }
            if (jdbc.update("UPDATE sys_chat_mailbox_task_run SET status=?,result_json=? WHERE request_id=? AND node_index=? "
                    + "AND status IN ('PLANNED','RUNNING')", status.name(), body, claim.request().id(), index) != 1)
                throw new MailboxException("子任务已经结束。");
            return result;
        });
    }

    /** 持久化计数共享给所有专家，原子比较预算，拒绝后不会派发本次模型或工具。 */
    @Override public void reserveBudget(Claim claim, long input, long output, int modelCalls, int toolCalls,
            long maxInput, long maxOutput, int maxModels, int maxTools) {
        guarded(claim, false, () -> {
            if (input < 0 || output < 0 || modelCalls < 0 || toolCalls < 0 || jdbc.update(
                    "UPDATE sys_chat_mailbox_request SET input_tokens=input_tokens+?,reserved_output_tokens=reserved_output_tokens+?,"
                    + "model_calls=model_calls+?,tool_calls=tool_calls+? WHERE id=? AND input_tokens+?<=? AND reserved_output_tokens+?<=? "
                    + "AND model_calls+?<=? AND tool_calls+?<=?", input, output, modelCalls, toolCalls, claim.request().id(),
                    input, maxInput, output, maxOutput, modelCalls, maxModels, toolCalls, maxTools) != 1)
                throw new MailboxException("本次请求的共享模型或工具额度已用完，请根据已保存结果继续。");
            return null;
        });
    }

    private void checkIdentity(Claim claim, TaskContext context) {
        var command = claim.request().command();
        if (!command.userId().equals(context.userId()) || !command.chatId().equals(context.chatId()) || !command.requestId().equals(context.requestId()))
            throw new MailboxException("子任务归属与父请求不一致。");
    }

    /** 权威检查点在同一短事务内检查代次并写入；临界段已结束的旧实例只能补齐自己的中断事实。 */
    @Override
    public <T> T guarded(Claim claim, boolean finishingCriticalSection, Supplier<T> work) {
        return transactions.execute(tx -> {
            Owner owner = owner(claim.request().command().chatId());
            if (!matches(owner, claim) || (!owner.live() || owner.blocked())
                    && !(finishingCriticalSection && owner.critical())) throw MailboxException.lost();
            Request request = find(claim.request().command().userId(), claim.request().command().requestId()).orElseThrow();
            Boolean cancelled = jdbc.queryForObject("SELECT cancel_requested FROM sys_chat_mailbox_request WHERE id=?", Boolean.class, request.id());
            if (!finishingCriticalSection && (request.status() != Status.RUNNING || Boolean.TRUE.equals(cancelled))) throw MailboxException.lost();
            Map<String, Object> binding = binding(request.id());
            if (binding.get("resolved_task_id") != null) tasks.requireBinding(request.command().userId(), request.command().chatId(),
                    String.valueOf(binding.get("resolved_task_id")), ((Number) binding.get("task_history_revision")).longValue());
            return work.get();
        });
    }

    /** 工具派发前落库临界段标记，租约失效不能绕过可能仍在执行的业务操作。 */
    @Override
    public void beginCritical(Claim claim) {
        guarded(claim, false, () -> { jdbc.update("UPDATE sys_chat_mailbox SET critical_section=1 WHERE chat_id=?",
                claim.request().command().chatId()); return null; });
    }

    /** 只有同一代次确实结束并保存事实，才清除临界段；绝不清理新实例的执行权。 */
    @Override
    public void endCritical(Claim claim, boolean safe) {
        transactions.executeWithoutResult(tx -> {
            Owner owner = owner(claim.request().command().chatId());
            if (!matches(owner, claim) || !owner.critical() || !safe) return;
            Map<String, Object> binding = binding(claim.request().id());
            tasks.settled(claim.request().command().userId(), claim.request().command().chatId(), taskId(binding));
            for (Map<String, Object> child : childBindings(claim.request().id()))
                tasks.settled(claim.request().command().userId(), claim.request().command().chatId(), child.get("task_id").toString());
            if (owner.blocked()) jdbc.update("UPDATE sys_chat_mailbox SET blocked=0,critical_section=0,active_request_id=NULL,"
                    + "owner_key=NULL,lease_until=NULL WHERE chat_id=?", claim.request().command().chatId());
            else jdbc.update("UPDATE sys_chat_mailbox SET critical_section=0 WHERE chat_id=?", claim.request().command().chatId());
        });
    }

    /** 确认消费标记参与反馈消息的事务，重启能区分尚未接收与已经接收的反馈。 */
    @Override
    public void consumeConfirmation(Claim claim) {
        guarded(claim, true, () -> {
            jdbc.update("UPDATE sys_chat_mailbox_request SET feedback_consumed=1 WHERE id=?", claim.request().id());
            return null;
        });
    }

    /** 事件在所有者检查之后提交；终态请求不接受迟到的模型输出。 */
    @Override
    public void appendEvents(Claim claim, List<AgentEvent> events, int maxChars) {
        guarded(claim, true, () -> {
            Request row = find(claim.request().command().userId(), claim.request().command().requestId()).orElseThrow();
            if (row.status() != Status.RUNNING) throw MailboxException.lost();
            append(row.id(), events, maxChars);
            return null;
        });
    }

    /** 请求终态、确认版本及执行权释放一起提交，事件观察者不会看到提前完成。 */
    @Override
    public void finish(Claim claim, Status status, String failure, String confirmationId, boolean quarantine) {
        if (!status.terminal()) throw new IllegalArgumentException("结束状态非法");
        guarded(claim, true, () -> {
            Map<String, Object> binding = binding(claim.request().id());
            List<Map<String, Object>> children = childBindings(claim.request().id());
            if (status == Status.WAITING_CONFIRMATION) {
                if (taskId(binding) == null) throw new IllegalStateException("确认请求尚未绑定任务");
                String target = children.stream().filter(child -> "WAITING_CONFIRMATION".equals(child.get("status")))
                        .map(child -> child.get("task_id").toString()).findFirst().orElse(taskId(binding));
                tasks.validateSubmission(claim.request().command().userId(), claim.request().command().chatId(), target, confirmationId, true);
            }
            finishChildren(claim.request().id(), claim.request().command().userId(), claim.request().command().chatId(), status, quarantine);
            tasks.requestFinished(claim.request().command().userId(), claim.request().command().chatId(), taskId(binding), status, quarantine);
            terminal(claim.request().id(), status, failure, confirmationId);
            if (quarantine) {
                jdbc.update("UPDATE sys_chat_mailbox SET blocked=1,critical_section=1 WHERE chat_id=?", claim.request().command().chatId());
                failQueued(claim.request().command().chatId(), "上一条请求的工具结果尚未确定，本条消息未执行。");
            } else {
                jdbc.update("UPDATE sys_chat_mailbox SET active_request_id=NULL,owner_key=NULL,lease_until=NULL,critical_section=0 WHERE chat_id=?",
                        claim.request().command().chatId());
            }
            return null;
        });
    }

    /** 按持久化序号读取有界页面，重连不启动第二条执行链。 */
    @Override
    public Page page(String userId, String requestId, long after, int limit) {
        Request request = find(userId, requestId).orElseThrow(() -> new MailboxException("请求不存在或无权读取。"));
        if (after < 0 || after > request.lastEvent()) throw new MailboxException("事件游标非法。");
        List<Event> events = jdbc.query("SELECT sequence_no,event_json FROM sys_chat_mailbox_event WHERE request_id=? "
                        + "AND sequence_no>? ORDER BY sequence_no LIMIT ?", (rs, row) -> new Event(rs.getLong(1), decode(rs.getString(2))),
                request.id(), after, limit);
        return new Page(request, events);
    }

    /** 排队请求可直接取消，活动请求记录停止意图，由真正的执行者在安全边界停止。 */
    @Override
    public void cancel(String userId, String requestId) {
        Request request = find(userId, requestId).orElseThrow(() -> new MailboxException("请求不存在或无权操作。"));
        transactions.executeWithoutResult(tx -> {
            owner(request.command().chatId());
            Request latest = find(userId, requestId).orElseThrow();
            if (latest.status() == Status.QUEUED) terminal(latest.id(), Status.CANCELLED, "本条消息已取消，未开始执行。", null);
            else if (latest.status() == Status.RUNNING) jdbc.update("UPDATE sys_chat_mailbox_request SET cancel_requested=1 WHERE id=?", latest.id());
        });
    }

    /** 会话行是入队、领取、保存和结束共同的短事务串行点。 */
    private Owner owner(String chatId) {
        return jdbc.queryForObject("SELECT user_id,active_request_id,owner_key,epoch,lease_until>CURRENT_TIMESTAMP(6) AS live,"
                        + "critical_section,blocked FROM sys_chat_mailbox WHERE chat_id=? FOR UPDATE",
                (rs, row) -> new Owner(rs.getString("user_id"), rs.getObject("active_request_id", Long.class), rs.getString("owner_key"),
                        rs.getLong("epoch"), rs.getBoolean("live"), rs.getBoolean("critical_section"), rs.getBoolean("blocked")), chatId);
    }

    /** 随机所有者和递增代次共同防止迟到请求改变新的运行状态。 */
    private boolean matches(Owner owner, Claim claim) {
        return Objects.equals(owner.activeId(), claim.request().id()) && Objects.equals(owner.owner(), claim.owner()) && owner.epoch() == claim.epoch();
    }

    /** 重试 ID 不能借机改写消息、会话、入口或确认版本。 */
    private Request same(Request row, Command expected) {
        if (!row.command().equals(expected)) throw new MailboxException("请求 ID 已用于其他内容，请使用新的请求 ID。");
        return row;
    }

    /** 在入队和领取时都核对确认版本，避免排队期间报价更新后旧反馈被误用。 */
    private void checkConfirmation(Command command) {
        tasks.validateSubmission(command.userId(), command.chatId(), command.taskId(), command.confirmationId(), command.kind() == Kind.RESUME);
    }

    /** 终态元数据总是追加在之前的消息之后，不依赖某个实例的内存订阅者。 */
    private void terminal(long id, Status status, String failure, String confirmationId) {
        String previous = jdbc.queryForObject("SELECT status FROM sys_chat_mailbox_request WHERE id=?", String.class, id);
        if (previous != null && Status.valueOf(previous).terminal()) return;
        List<String> keys = jdbc.queryForList("SELECT request_key FROM sys_chat_mailbox_request WHERE id=?", String.class, id);
        List<AgentEvent> events = new ArrayList<>();
        if (failure != null) events.add(AgentEvent.error(failure));
        Map<String, Object> target = binding(id);
        String userId = jdbc.queryForObject("SELECT user_id FROM sys_chat_mailbox_request WHERE id=?", String.class, id);
        String chatId = jdbc.queryForObject("SELECT chat_id FROM sys_chat_mailbox_request WHERE id=?", String.class, id);
        if (taskId(target) != null) events.add(new AgentEvent("task", tasks.get(userId, chatId, taskId(target)).view()));
        for (Map<String, Object> child : childBindings(id)) {
            Map<String, Object> task = tasks.get(userId, chatId, child.get("task_id").toString()).view();
            events.add(new AgentEvent("task", task));
            // 终态重新读取任务事实，避免此前成功结果掩盖后来发生的写结果隔离。
            events.add(new AgentEvent("task_run", Map.of("nodeIndex", child.get("node_index"), "taskId", child.get("task_id"),
                    "status", child.get("status"), "task", task)));
        }
        events.add(metadata(keys.getFirst(), status, confirmationId));
        append(id, events, Integer.MAX_VALUE);
        jdbc.update("UPDATE sys_chat_mailbox_request SET status=?,failure=?,finished_at=CURRENT_TIMESTAMP(6) WHERE id=?", status.name(), failure, id);
    }

    /** 隔离后明确结束尚未派发的消息，避免前端永久等待或把未执行消息当作成功。 */
    private void failQueued(String chatId, String reason) {
        for (Long id : jdbc.queryForList("SELECT id FROM sys_chat_mailbox_request WHERE chat_id=? AND status='QUEUED'", Long.class, chatId))
            terminal(id, Status.FAILED, reason, null);
    }

    /** 事件序号与字符预算在会话事务中推进，批量提交减少逐 token 的数据库访问。 */
    private void append(long id, List<AgentEvent> events, int maxChars) {
        if (events.isEmpty()) return;
        Map<String, Object> current = jdbc.queryForMap("SELECT event_seq,event_chars FROM sys_chat_mailbox_request WHERE id=?", id);
        long sequence = ((Number) current.get("event_seq")).longValue();
        long chars = ((Number) current.get("event_chars")).longValue();
        for (AgentEvent event : events) {
            String body = encode(event);
            if (chars + body.length() > maxChars) throw new MailboxException("本次请求的事件保存额度已用完，请根据已有结果继续。");
            jdbc.update("INSERT INTO sys_chat_mailbox_event(request_id,sequence_no,event_json) VALUES(?,?,?)", id, ++sequence, body);
            chars += body.length();
        }
        jdbc.update("UPDATE sys_chat_mailbox_request SET event_seq=?,event_chars=? WHERE id=?", sequence, chars, id);
    }

    /** 固定字段映射，不使用外部提供的类型名反序列化。 */
    private Request request(ResultSet rs, int row) throws SQLException {
        return new Request(rs.getLong("id"), new Command(rs.getString("request_key"), rs.getString("chat_id"), rs.getString("user_id"),
                rs.getString("prompt"), Kind.valueOf(rs.getString("kind")), rs.getString("confirmation_id"), rs.getString("task_hint_id"), rs.getString("intent_hint")),
                Status.valueOf(rs.getString("status")), rs.getString("failure"), rs.getLong("event_seq"));
    }

    private String encode(AgentEvent event) {
        try { return json.writeValueAsString(event); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("事件序列化失败", failure); }
    }

    private AgentEvent decode(String body) {
        try { return json.readValue(body, AgentEvent.class); }
        catch (JsonProcessingException failure) { throw new IllegalStateException("持久化事件格式非法", failure); }
    }

    /** 请求元数据给客户端关联事件与最新确认版本，业务事件原格式保持一致。 */
    private AgentEvent metadata(String requestId, Status status, String confirmationId) {
        Map<String, Object> values = new java.util.LinkedHashMap<>();
        values.put("requestId", requestId);
        values.put("status", status.name());
        if (confirmationId != null) values.put("confirmationId", confirmationId);
        return new AgentEvent("request", values);
    }

    /** 实际路由与输入提示分开存储，供终态和历史版本保护使用。 */
    private Map<String, Object> binding(long id) {
        return jdbc.queryForMap("SELECT resolved_task_id,resolved_intent,task_history_revision FROM sys_chat_mailbox_request WHERE id=?", id);
    }

    private String taskId(Map<String, Object> binding) {
        return binding.get("resolved_task_id") == null ? null : String.valueOf(binding.get("resolved_task_id"));
    }

    private List<Map<String, Object>> childBindings(long request) {
        return jdbc.queryForList("SELECT node_index,task_id,status FROM sys_chat_mailbox_task_run WHERE request_id=? ORDER BY node_index", request);
    }

    /** 正常结束和租约失效共用子运行收尾，已完成结果保留，未启动步骤明确标记未执行。 */
    private void finishChildren(long request, String userId, String chatId, Status status, boolean quarantine) {
        for (Map<String, Object> child : childBindings(request)) {
            if ("PLANNED".equals(child.get("status")) || "RUNNING".equals(child.get("status"))) {
                if (status == Status.COMPLETED || status == Status.WAITING_CONFIRMATION)
                    throw new IllegalStateException("子任务尚未结束，父请求不能完成");
                jdbc.update("UPDATE sys_chat_mailbox_task_run SET status='INTERRUPTED' WHERE request_id=? AND node_index=?",
                        request, child.get("node_index"));
            }
            if (quarantine) tasks.requestFinished(userId, chatId, child.get("task_id").toString(), status, true);
        }
    }
}
