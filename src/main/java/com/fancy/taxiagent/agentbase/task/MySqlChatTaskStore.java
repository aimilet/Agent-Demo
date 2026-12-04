/** MySQL 任务存储：独立保存订单草稿、确认和历史关联，Redis 缓存必须匹配权威状态版本。 */
package com.fancy.taxiagent.agentbase.task;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fancy.taxiagent.agentbase.memory.HistoryCleared;
import com.fancy.taxiagent.agentbase.memory.HistorySource;
import com.fancy.taxiagent.agentbase.memory.MessageParser;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;

@Service
public class MySqlChatTaskStore implements ChatTaskStore, InitializingBean {
    private static final String META = "task_id,chat_id,user_id,intent,status,reference_task_id,revision,draft_revision,history_revision,"
            + "confirmation_id,pending_call_id,approved_revision,order_id,quarantined";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final StringRedisTemplate redis;
    private final MessageParser messages;

    public MySqlChatTaskStore(DataSource source, PlatformTransactionManager manager, ObjectMapper json,
            StringRedisTemplate redis, MessageParser messages) {
        this.jdbc = new JdbcTemplate(source);
        this.transactions = new TransactionTemplate(manager);
        this.json = json.copy().deactivateDefaultTyping();
        this.redis = redis;
        this.messages = messages;
    }

    /** 缺少任务迁移时启动失败，不能把已接受的工作退回进程内状态。 */
    @Override public void afterPropertiesSet() {
        jdbc.queryForList("SELECT " + META + ",state_json FROM sys_chat_task LIMIT 0");
        jdbc.queryForList("SELECT task_id,message_id FROM sys_chat_task_message LIMIT 0");
        jdbc.queryForList("SELECT task_id,chat_id,covered_message_id,summary_json,revision FROM sys_chat_task_context_snapshot LIMIT 0");
        jdbc.queryForList("SELECT task_id,chat_id,call_id FROM sys_chat_tool_repsonse LIMIT 0");
    }

    /** 只对明确提交的确认查权威版本，其他任务的普通消息可以正常入队。 */
    @Override public void validateSubmission(String userId, String chatId, String taskId, String confirmationId, boolean resume) {
        TaskRules.identity(userId, chatId, taskId);
        if (taskId != null) metadata(userId, chatId, taskId, false);
        if (resume && confirmationId == null) throw new MailboxException("恢复确认需要最新确认 ID。");
        if (confirmationId != null) {
            if (!confirmationId.matches("[A-Za-z0-9_-]{1,64}")) throw new MailboxException("确认身份非法。");
            ChatTask task = confirmation(userId, chatId, confirmationId);
            if (taskId != null && !taskId.equals(task.taskId())) throw new MailboxException("确认不属于所选任务。");
        }
    }

    /** 选择任务与创建记录由邮箱执行者事务串行保护，不能覆盖一条尚未完成的订单。 */
    @Override public TaskContext bind(String userId, String chatId, String requestId, ChatIntent requestedIntent, TaskAction requestedAction,
            String taskHint, String selectedTaskId, String confirmationId) {
        TaskRules.identity(userId, chatId, taskHint);
        TaskRules.identity(userId, chatId, selectedTaskId);
        if (requestedIntent == null || requestedIntent == ChatIntent.DANGER || requestedAction == null) throw new MailboxException("任务路由非法。");
        if (taskHint != null && selectedTaskId != null && !taskHint.equals(selectedTaskId))
            throw new MailboxException("消息中的任务引用不一致，请明确目标任务。");
        String target = taskHint == null ? selectedTaskId : taskHint;
        return transactions.execute(tx -> {
            ChatIntent intent = requestedIntent;
            TaskAction action = requestedAction;
            ChatTask chosen = target == null ? null : get(userId, chatId, target);
            if (confirmationId != null) {
                if (intent != ChatIntent.ORDER) throw new MailboxException("普通查询请勿附带下单确认 ID。");
                validateSubmission(userId, chatId, target, confirmationId, true);
                chosen = get(userId, chatId, confirmation(userId, chatId, confirmationId).taskId());
            }
            String reference = null;
            if (intent == ChatIntent.ORDER) {
                if (chosen != null && chosen.intent() != ChatIntent.ORDER) throw new MailboxException("所选任务不是下单任务。");
                ChatTask active = latest(userId, chatId, ChatIntent.ORDER, true);
                if (chosen == null) chosen = active;
                if (action == TaskAction.CONFIRM && confirmationId == null) throw new MailboxException("请使用最新确认卡片提交下单确认。");
                if (chosen == null) {
                    if (action == TaskAction.CANCEL || action == TaskAction.CONFIRM) throw new MailboxException("没有可操作的下单草稿。");
                    chosen = create(userId, chatId, intent, null);
                } else {
                    if (chosen.status() == ChatTask.Status.COMPLETED || chosen.status() == ChatTask.Status.CANCELLED)
                        throw new MailboxException("该下单任务已结束，请开始新的任务或查询已有订单。");
                    if (action == TaskAction.NEW && active != null && (!active.state().isEmpty() || active.pendingCallId() != null))
                        throw new MailboxException("当前已有未完成下单任务，请先继续或取消该草稿。");
                }
                // 继续查看待确认任务只读展示，不将新 USER 插入尚未回答的工具组。
                if (chosen.status() == ChatTask.Status.WAITING_CONFIRMATION && confirmationId == null
                        && (action == TaskAction.CONTINUE || action == TaskAction.QUERY)) {
                    reference = chosen.taskId();
                    intent = ChatIntent.ORDER_QUERY;
                    chosen = queryTask(userId, chatId, intent, reference);
                    action = TaskAction.QUERY;
                }
            } else {
                if (chosen != null && chosen.intent() == ChatIntent.ORDER) {
                    reference = chosen.taskId();
                    chosen = null;
                } else if (chosen != null && chosen.intent() != intent) {
                    throw new MailboxException("所选任务与本轮意图不匹配。");
                }
                if (chosen == null) {
                    if (reference == null && (intent == ChatIntent.ORDER_QUERY || intent == ChatIntent.SUPPORT)) {
                        ChatTask order = latest(userId, chatId, ChatIntent.ORDER, true);
                        if (order == null) order = latest(userId, chatId, ChatIntent.ORDER, false);
                        if (order != null && order.status() != ChatTask.Status.CANCELLED) reference = order.taskId();
                    }
                    chosen = intent == ChatIntent.COORDINATOR ? create(userId, chatId, intent, null) : queryTask(userId, chatId, intent, reference);
                } else reference = chosen.referenceTaskId();
            }
            if (chosen.quarantined()) throw new MailboxException("该任务的操作结果尚未确定，请先核对业务状态。");
            if (chosen.status() == ChatTask.Status.CANCELLED) throw new MailboxException("该任务已取消。");
            boolean feedback = chosen.intent() == ChatIntent.ORDER && chosen.pendingCallId() != null;
            return new TaskContext(userId, chatId, requestId, chosen.taskId(), intent, action, reference,
                    chosen.confirmationId(), chosen.historyRevision(), feedback);
        });
    }

    /** 只复用同意图、同业务引用的查询历史，切换订单时创建新的查询任务。 */
    private ChatTask queryTask(String userId, String chatId, ChatIntent intent, String reference) {
        ChatTask prior = latest(userId, chatId, intent, false);
        return prior != null && !prior.quarantined() && prior.status() != ChatTask.Status.CANCELLED
                && Objects.equals(reference, prior.referenceTaskId()) ? prior : create(userId, chatId, intent, reference);
    }

    /** 任务身份由服务端生成，下单的唯一开放标记防止第二条草稿占用同一聊天。 */
    private ChatTask create(String userId, String chatId, ChatIntent intent, String reference) {
        String id = UUID.randomUUID().toString();
        jdbc.update("INSERT INTO sys_chat_task(task_id,chat_id,user_id,intent,reference_task_id,open_order,state_json) VALUES(?,?,?,?,?,?, '{}')",
                id, chatId, userId, intent.name(), reference, intent == ChatIntent.ORDER ? 1 : null);
        return get(userId, chatId, id);
    }

    /** 路由与界面只读取有界任务列表。 */
    @Override public List<ChatTask> list(String userId, String chatId, int limit) {
        TaskRules.identity(userId, chatId, null);
        if (limit < 1 || limit > 32) throw new MailboxException("任务列表页长非法。");
        return jdbc.query("SELECT " + META + ",state_json FROM sys_chat_task WHERE user_id=? AND chat_id=? ORDER BY updated_at DESC,created_at DESC,task_id LIMIT ?",
                (rs, index) -> row(rs, decode(rs.getString("state_json"))), userId, chatId, limit);
    }

    /** 选择指定类型最近的任务，开放草稿与已完成任务有独立语义。 */
    private ChatTask latest(String userId, String chatId, ChatIntent intent, boolean open) {
        List<ChatTask> rows = jdbc.query("SELECT " + META + ",state_json FROM sys_chat_task WHERE user_id=? AND chat_id=? AND intent=? "
                + (open ? "AND open_order=1 " : "") + "ORDER BY updated_at DESC,created_at DESC,task_id LIMIT 1",
                (rs, index) -> row(rs, decode(rs.getString("state_json"))), userId, chatId, intent.name());
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 缓存版本必须匹配数据库元数据，失效缓存不能恢复过期报价或旧字段。 */
    @Override public ChatTask get(String userId, String chatId, String taskId) {
        ChatTask meta = metadata(userId, chatId, taskId, false);
        String cached = redis.opsForValue().get(RedisKeyConstants.chatTaskStateKey(taskId));
        if (cached != null) {
            JsonNode packet = tree(cached);
            if (packet == null || !packet.isObject() || !packet.path("revision").isIntegralNumber() || !packet.path("state").isObject())
                throw new IllegalStateException("任务缓存格式非法");
            if (packet.path("revision").longValue() == meta.revision()) return withState(meta, decode(packet.path("state").toString()));
        }
        List<String> states = jdbc.queryForList("SELECT state_json FROM sys_chat_task WHERE task_id=? AND revision=?", String.class, taskId, meta.revision());
        if (states.isEmpty()) throw new MailboxException("任务状态发生更新，请重试当前消息。");
        ChatTask result = withState(meta, decode(states.getFirst()));
        cacheAfterCommit(result);
        return result;
    }

    /** 读取身份与版本时使用当前锁定读，检查点不能越过历史清空。 */
    @Override public void requireBinding(String userId, String chatId, String taskId, long historyRevision) {
        ChatTask task = metadata(userId, chatId, taskId, TransactionSynchronizationManager.isActualTransactionActive());
        if (task.historyRevision() != historyRevision) throw new MailboxException("任务历史已经变更，请重新提交消息。");
    }

    /** 任务状态操作在同一短事务内锁住当前记录，模型和外部工具不会占此锁。 */
    private ChatTask locked(TaskContext context) {
        TaskRules.identity(context.userId(), context.chatId(), context.taskId());
        List<ChatTask> rows = jdbc.query("SELECT " + META + ",state_json FROM sys_chat_task WHERE task_id=? AND user_id=? AND chat_id=? FOR UPDATE",
                (rs, index) -> row(rs, decode(rs.getString("state_json"))), context.taskId(), context.userId(), context.chatId());
        if (rows.isEmpty() || rows.getFirst().historyRevision() != context.historyRevision())
            throw new MailboxException("任务不存在、无权操作或历史已变更。");
        return rows.getFirst();
    }

    private ChatTask metadata(String userId, String chatId, String taskId, boolean lock) {
        TaskRules.identity(userId, chatId, taskId);
        if (taskId == null) throw new MailboxException("缺少任务身份。");
        List<ChatTask> rows = jdbc.query("SELECT " + META + " FROM sys_chat_task WHERE task_id=? AND user_id=? AND chat_id=?" + (lock ? " FOR UPDATE" : ""),
                (rs, index) -> row(rs, Map.of()), taskId, userId, chatId);
        if (rows.isEmpty()) throw new MailboxException("任务不存在或无权操作。");
        return rows.getFirst();
    }

    private ChatTask confirmation(String userId, String chatId, String id) {
        List<String> found = jdbc.queryForList("SELECT task_id FROM sys_chat_task WHERE user_id=? AND chat_id=? AND confirmation_id=? "
                + "AND intent='ORDER' AND status='WAITING_CONFIRMATION' AND pending_call_id IS NOT NULL AND quarantined=0", String.class, userId, chatId, id);
        if (found.isEmpty()) throw new MailboxException("确认已失效，请使用最新报价。");
        return metadata(userId, chatId, found.getFirst(), false);
    }

    /** 模型上下文从关联表分页获取，完整聊天显示仍读取原始日志。 */
    @Override public List<Message> page(TaskContext context, long after, int limit) {
        requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
        if (after < 0 || limit < 1 || limit > 2000) throw new MailboxException("任务历史分页非法。");
        return jdbc.query("SELECT m.id,m.message_text FROM sys_chat_task_message t JOIN sys_messages m ON m.id=t.message_id "
                + "WHERE t.task_id=? AND m.chat_id=? AND m.id>? ORDER BY m.id LIMIT ?",
                (rs, index) -> TaskMessages.view(HistorySource.withId(messages.unparse(rs.getString(2)), rs.getLong(1)), context),
                context.taskId(), context.chatId(), after, limit);
    }

    /** 关联只接受真实入库 ID 和服务端任务标记，避免把另一个任务的日志改归属。 */
    @Override public void link(TaskContext context, List<Message> saved) {
        requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
        for (Message message : saved) {
            long id = HistorySource.id(message);
            boolean owned = context.taskId().equals(message.getMetadata().get(TaskMessages.TASK_ID))
                    && context.intent().name().equals(message.getMetadata().get(TaskMessages.INTENT));
            if (id <= 0 || !owned && !TaskMessages.shared(message, context))
                throw new IllegalStateException("检查点任务标记或权威消息 ID 缺失");
            Integer savedHere = jdbc.queryForObject("SELECT COUNT(*) FROM sys_messages WHERE id=? AND chat_id=?", Integer.class, id, context.chatId());
            if (savedHere == null || savedHere != 1) throw new IllegalStateException("检查点消息不属于当前会话");
            jdbc.update("INSERT IGNORE INTO sys_chat_task_message(task_id,message_id) VALUES(?,?)", context.taskId(), id);
        }
        jdbc.update("UPDATE sys_chat_task SET updated_at=CURRENT_TIMESTAMP(6) WHERE task_id=?", context.taskId());
    }

    /** 一次工具返回后批量提交状态差异，避免逐字段持有事务和发布半份报价。 */
    @Override public ChatTask commitOrder(TaskContext context, ChatTask expected, Map<String, String> fields, String orderId) {
        if (!context.order()) throw new MailboxException("当前专家没有修改下单草稿的权限。");
        TaskRules.state(fields);
        return transactions.execute(tx -> {
            ChatTask current = locked(context);
            if (current.revision() != expected.revision() || current.status() != ChatTask.Status.ACTIVE)
                throw new MailboxException("下单任务状态已变化，不能提交旧工具结果。");
            boolean changedInput = TaskRules.INPUT_FIELDS.stream()
                    .anyMatch(key -> !Objects.equals(current.state().get(key), fields.get(key)));
            boolean changedQuote = java.util.stream.Stream.concat(TaskRules.INPUT_FIELDS.stream(), TaskRules.QUOTE_FIELDS.stream())
                    .anyMatch(key -> !Objects.equals(current.state().get(key), fields.get(key)));
            Map<String, String> next = new LinkedHashMap<>(fields);
            // 参数变化使整份路线与报价失效，不能沿用旧目的地的距离或确认标记。
            if (changedInput) {
                TaskRules.invalidateQuote(next);
            }
            if (changedQuote) next.remove("ReadyForCreate");
            long draftRevision = current.draftRevision() + (changedQuote ? 1 : 0);
            String confirmation = changedQuote ? null : current.confirmationId();
            Long approved = changedQuote ? null : current.approvedRevision();
            if (orderId != null) {
                if (!orderId.matches("[0-9]{1,19}") || !Objects.equals(current.approvedRevision(), current.draftRevision()))
                    throw new MailboxException("创建结果或下单授权非法。");
                confirmation = null;
            }
            jdbc.update("UPDATE sys_chat_task SET state_json=?,revision=revision+1,draft_revision=?,confirmation_id=?,approved_revision=?,"
                    + "order_id=?,status=?,open_order=? WHERE task_id=?", encode(next), draftRevision, confirmation, approved, orderId,
                    orderId == null ? "ACTIVE" : "COMPLETED", orderId == null ? 1 : null, context.taskId());
            ChatTask result = locked(context);
            cacheAfterCommit(result);
            return result;
        });
    }

    /** 真实算价事实和待确认调用同时存在时才发布确认版本。 */
    @Override public void publishConfirmation(TaskContext context, String confirmationId, String callId) {
        transactions.executeWithoutResult(tx -> {
            ChatTask task = locked(context);
            if (!context.order() || task.status() != ChatTask.Status.ACTIVE || !"true".equals(task.state().get("ReadyforConfirm"))
                    || !task.state().keySet().containsAll(Set.of("EST_PRICE", "EST_DISTANCE_KM", "EST_TIME"))
                    || confirmationId == null || !confirmationId.matches("[A-Za-z0-9_-]{1,64}")
                    || callId == null || !callId.matches("[A-Za-z0-9_.:-]{1,128}"))
                throw new MailboxException("订单尚未形成可确认的报价。");
            jdbc.update("UPDATE sys_chat_task SET status='WAITING_CONFIRMATION',confirmation_id=?,pending_call_id=?,approved_revision=NULL WHERE task_id=?",
                    confirmationId, callId, context.taskId());
        });
    }

    /** 用户原话先配对保存，再消费其目标确认；修改反馈同步清除旧算价与创建标记。 */
    @Override public void acceptFeedback(TaskContext context, String feedback) {
        transactions.executeWithoutResult(tx -> {
            ChatTask task = locked(context);
            if (!context.order() || task.status() != ChatTask.Status.WAITING_CONFIRMATION || task.pendingCallId() == null
                    || !Objects.equals(context.confirmationId(), task.confirmationId()))
                throw new MailboxException("目标订单确认已失效。");
            boolean approved = context.action() == TaskAction.CONFIRM && TaskRules.approval(feedback);
            if (context.action() == TaskAction.CONFIRM && !approved) throw new MailboxException("请明确确认当前订单参数。");
            Map<String, String> state = new LinkedHashMap<>(task.state());
            state.remove("ReadyForCreate");
            if (context.action() == TaskAction.UPDATE) {
                TaskRules.invalidateQuote(state);
            }
            jdbc.update("UPDATE sys_chat_task SET status='ACTIVE',confirmation_id=NULL,pending_call_id=NULL,approved_revision=?,state_json=?,"
                    + "revision=revision+1,draft_revision=draft_revision+? WHERE task_id=?",
                    approved ? task.draftRevision() : null, encode(state), context.action() == TaskAction.UPDATE ? 1 : 0, context.taskId());
            cacheAfterCommit(locked(context));
        });
    }

    /** 草稿取消不能撤销已创建的业务订单。 */
    @Override public void cancelDraft(TaskContext context) {
        transactions.executeWithoutResult(tx -> {
            ChatTask task = locked(context);
            if (!context.order() || task.status() == ChatTask.Status.COMPLETED) throw new MailboxException("只能取消尚未创建的下单草稿。");
            jdbc.update("UPDATE sys_chat_task SET status='CANCELLED',open_order=NULL,confirmation_id=NULL,pending_call_id=NULL,approved_revision=NULL WHERE task_id=?", context.taskId());
        });
    }

    /** 隔离只标记事实不确定，不改变工具正在提交的状态版本；正常下单结束不关闭聊天。 */
    @Override public void requestFinished(String userId, String chatId, String taskId, ChatMailboxStore.Status status, boolean quarantine) {
        if (taskId == null) return;
        ChatTask task = metadata(userId, chatId, taskId, true);
        if (quarantine) jdbc.update("UPDATE sys_chat_task SET quarantined=1 WHERE task_id=?", taskId);
        else if (task.intent() != ChatIntent.ORDER && status == ChatMailboxStore.Status.COMPLETED)
            jdbc.update("UPDATE sys_chat_task SET status='COMPLETED' WHERE task_id=?", taskId);
    }

    @Override public void settled(String userId, String chatId, String taskId) {
        if (taskId != null) {
            metadata(userId, chatId, taskId, true);
            jdbc.update("UPDATE sys_chat_task SET quarantined=0 WHERE task_id=?", taskId);
        }
    }

    /** 只有显式选定的订单来源进入共享数据，其他任务不获得其完整历史。 */
    @Override public Map<String, Object> sharedFacts(TaskContext context) {
        if (context.referenceTaskId() == null) return Map.of();
        ChatTask source = get(context.userId(), context.chatId(), context.referenceTaskId());
        if (source.intent() != ChatIntent.ORDER) throw new MailboxException("共享来源不是订单任务。");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sourceTaskId", source.taskId());
        result.put("sourceVersion", source.draftRevision());
        result.put("status", source.quarantined() ? "QUARANTINED" : source.status().name());
        Set<String> allowed = context.intent() == ChatIntent.WEATHER || context.intent() == ChatIntent.DAILY
                ? Set.of("START_ADDRESS", "START_LAT", "START_LNG", "END_ADDRESS", "END_LAT", "END_LNG")
                : new HashSet<>(source.state().keySet());
        Map<String, String> facts = new LinkedHashMap<>();
        source.state().forEach((key, value) -> {
            if (allowed.contains(key) && !TaskRules.FLAGS.contains(key) && !key.equals("MONGO_TRACE_ID")) facts.put(key, value);
        });
        result.put("facts", facts);
        if (source.orderId() != null && context.intent() != ChatIntent.WEATHER && context.intent() != ChatIntent.DAILY)
            result.put("orderId", source.orderId());
        return result;
    }

    @Override public String restorableChat(String userId) {
        TaskRules.identity(userId, "request", null);
        List<String> rows = jdbc.queryForList("SELECT chat_id FROM sys_chat_task WHERE user_id=? AND intent='ORDER' AND open_order=1 ORDER BY updated_at DESC LIMIT 1",
                String.class, userId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 清空历史使任务绑定版本失效，旧执行者不能把已删除的上下文补写回来。 */
    @EventListener public void historyCleared(HistoryCleared event) {
        List<String> ids = jdbc.queryForList("SELECT task_id FROM sys_chat_task WHERE chat_id=?", String.class, event.chatId());
        jdbc.update("DELETE t FROM sys_chat_task_message t JOIN sys_chat_task s ON s.task_id=t.task_id WHERE s.chat_id=?", event.chatId());
        jdbc.update("UPDATE sys_chat_task SET history_revision=history_revision+1,revision=revision+1,state_json='{}',confirmation_id=NULL,pending_call_id=NULL,"
                + "approved_revision=NULL,open_order=NULL,status=IF(order_id IS NULL,'CANCELLED','COMPLETED') WHERE chat_id=?", event.chatId());
        afterCommit(() -> ids.forEach(id -> redis.delete(RedisKeyConstants.chatTaskStateKey(id))));
    }

    /** 固定字段反序列化，不接受对象类型名或非字符串的草稿值。 */
    private Map<String, String> decode(String body) {
        JsonNode node = tree(body);
        if (node == null || !node.isObject() || node.size() > 32) throw new IllegalStateException("任务状态格式非法");
        Map<String, String> result = new LinkedHashMap<>();
        node.fields().forEachRemaining(field -> {
            if (!field.getValue().isTextual()) throw new IllegalStateException("任务状态必须是字符串字段");
            result.put(field.getKey(), field.getValue().textValue());
        });
        TaskRules.state(result);
        return result;
    }

    private JsonNode tree(String body) {
        if (body == null || body.length() > 131072) throw new IllegalStateException("任务状态长度非法");
        try { return json.readTree(body); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("任务状态 JSON 非法", invalid); }
    }

    private String encode(Object body) {
        try { return json.writeValueAsString(body); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("任务状态序列化失败", invalid); }
    }

    /** 缓存只在事务提交后可见，版本随权威状态变化。 */
    private void cacheAfterCommit(ChatTask task) {
        afterCommit(() -> redis.opsForValue().set(RedisKeyConstants.chatTaskStateKey(task.taskId()),
                encode(Map.of("revision", task.revision(), "state", task.state())), Duration.ofHours(24)));
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else action.run();
    }

    private ChatTask row(ResultSet rs, Map<String, String> state) throws SQLException {
        return new ChatTask(rs.getString("task_id"), rs.getString("chat_id"), rs.getString("user_id"),
                ChatIntent.valueOf(rs.getString("intent")), ChatTask.Status.valueOf(rs.getString("status")), rs.getString("reference_task_id"),
                rs.getLong("revision"), rs.getLong("draft_revision"), rs.getLong("history_revision"), rs.getString("confirmation_id"),
                rs.getString("pending_call_id"), rs.getObject("approved_revision", Long.class), rs.getString("order_id"), rs.getBoolean("quarantined"), state);
    }

    private ChatTask withState(ChatTask task, Map<String, String> state) {
        return new ChatTask(task.taskId(), task.chatId(), task.userId(), task.intent(), task.status(), task.referenceTaskId(),
                task.revision(), task.draftRevision(), task.historyRevision(), task.confirmationId(), task.pendingCallId(),
                task.approvedRevision(), task.orderId(), task.quarantined(), state);
    }
}
