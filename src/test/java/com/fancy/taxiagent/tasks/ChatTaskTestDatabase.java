/** 任务存储测试夹具：替换 JDBC 与 Redis，保留生产任务存储及 Spring 事务，不代表真实 MySQL 验证。 */
package com.fancy.taxiagent.tasks;

import com.fancy.taxiagent.agentbase.memory.HistorySource;
import com.fancy.taxiagent.agentbase.memory.MessageParser;
import com.fancy.taxiagent.agentbase.task.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.Message;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.*;

import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.mapper.RideOrderMapper;
import com.fancy.taxiagent.service.base.OrderCreationStore;
import com.fancy.taxiagent.service.base.OrderIdAllocator;
import com.fancy.taxiagent.config.RideOrderTimeoutProperties;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public final class ChatTaskTestDatabase {
    private final Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
    private final Map<Long, Message> messages = new LinkedHashMap<>();
    private final Map<Long, String> chats = new LinkedHashMap<>();
    private final Map<String, Set<Long>> links = new LinkedHashMap<>();
    private final MessageParser parser = new MessageParser();
    private long sequence;
    private long timestamp;
    public final Map<String, String> cache = new ConcurrentHashMap<>();
    public final TestTransactionManager manager = new TestTransactionManager();
    public final TransactionTemplate transactions = new TransactionTemplate(manager);
    public final MySqlChatTaskStore tasks;
    public final JdbcTemplate jdbc;
    public final RideOrderMapper rideOrders = mock(RideOrderMapper.class);
    public final Map<String, Map<String, Object>> creations = new LinkedHashMap<>();
    public final Map<Long, RideOrder> orders = new LinkedHashMap<>();
    public final Map<Long, Map<String, Object>> outbox = new LinkedHashMap<>();
    public final Map<Long, Map<String, Object>> timeouts = new LinkedHashMap<>();
    private long nextOrderId = 1001;

    /** 夹具解释当前生产 SQL 的存储语义，业务选择、校验和版本推进仍由 MySqlChatTaskStore 执行。 */
    @SuppressWarnings("unchecked")
    public ChatTaskTestDatabase() {
        jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenAnswer(invocation ->
                maps(invocation.getArgument(0), (Object[]) invocation.getRawArguments()[1]));
        when(jdbc.queryForList(anyString())).thenAnswer(invocation -> maps(invocation.getArgument(0), new Object[0]));
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenAnswer(invocation -> nextOrderId);
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(invocation ->
                query(invocation.getArgument(0), invocation.getArgument(1), (Object[]) invocation.getRawArguments()[2]));
        when(jdbc.queryForList(anyString(), eq(String.class), any(Object[].class))).thenAnswer(invocation ->
                strings(invocation.getArgument(0), (Object[]) invocation.getRawArguments()[2]));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(invocation -> {
            Object[] arguments = (Object[]) invocation.getRawArguments()[2];
            return Objects.equals(chats.get(((Number) arguments[0]).longValue()), arguments[1]) ? 1 : 0;
        });
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(invocation ->
                update(invocation.getArgument(0), (Object[]) invocation.getRawArguments()[1]));
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(invocation -> cache.get(invocation.getArgument(0)));
        doAnswer(invocation -> { cache.put(invocation.getArgument(0), invocation.getArgument(1)); return null; })
                .when(values).set(anyString(), anyString(), any(Duration.class));
        when(redis.delete(anyString())).thenAnswer(invocation -> cache.remove(invocation.getArgument(0)) != null);
        tasks = new MySqlChatTaskStore(mock(DataSource.class), manager, new ObjectMapper(), redis, parser);
        ReflectionTestUtils.setField(tasks, "jdbc", jdbc);
        when(rideOrders.insert(any(RideOrder.class))).thenAnswer(invocation -> {
            RideOrder order = invocation.getArgument(0);
            if (orders.containsKey(order.getOrderId())) throw new org.springframework.dao.DuplicateKeyException("重复订单");
            orders.put(order.getOrderId(), order);
            return 1;
        });
    }

    /** 业务订单和任务共享同一事务资源，可检查创建与任务结果一起提交或回滚。 */
    public OrderCreationStore creationStore() {
        OrderCreationStore store = new OrderCreationStore(mock(DataSource.class), manager, rideOrders, new RideOrderTimeoutProperties());
        ReflectionTestUtils.setField(store, "jdbc", jdbc);
        return store;
    }
    public OrderIdAllocator allocator() {
        OrderIdAllocator allocator = new OrderIdAllocator(mock(DataSource.class), manager);
        ReflectionTestUtils.setField(allocator, "jdbc", jdbc);
        return allocator;
    }

    private synchronized List<Map<String, Object>> maps(String sql, Object[] arguments) {
        if (sql.contains("FROM sys_ride_order_creation WHERE")) {
            Map<String, Object> stored = creations.get(arguments[0] + "/" + arguments[1]);
            if (stored == null) return List.of();
            Map<String, Object> result = new HashMap<>(stored);
            result.put("live", stored.get("lease") instanceof Long time && time > System.currentTimeMillis());
            return List.of(result);
        }
        if (sql.contains("FROM sys_ride_order_creation_outbox")) return outbox.values().stream()
                .filter(row -> !Boolean.TRUE.equals(row.get("delivered")))
                .filter(row -> !(row.get("lease") instanceof Long time) || time <= System.currentTimeMillis())
                .sorted(Comparator.comparingLong(row -> ((Number) row.get("order_id")).longValue())).limit(1).toList();
        throw new AssertionError("未覆盖的创建查询：" + sql);
    }

    /** 模拟聊天原始日志获得真实序号，任务关联另由检查点调用生产 link 方法。 */
    public synchronized List<Message> save(String chatId, List<Message> pending) {
        List<Message> saved = new ArrayList<>();
        for (Message message : pending) {
            Message persisted = HistorySource.withId(message, ++sequence);
            messages.put(sequence, persisted);
            chats.put(sequence, chatId);
            saved.add(persisted);
        }
        return saved;
    }

    public synchronized List<Message> history(String chatId) {
        return messages.entrySet().stream().filter(entry -> chatId.equals(chats.get(entry.getKey())))
                .map(Map.Entry::getValue).toList();
    }

    /** 为邮箱生命周期测试建立已算价草稿，确认发布仍由生产方法校验。 */
    public TaskContext quote(String userId, String chatId, String requestId) {
        TaskContext context = tasks.bind(userId, chatId, requestId, ChatIntent.ORDER, TaskAction.CONTINUE, null, null, null);
        ChatTask task = tasks.get(userId, chatId, context.taskId());
        tasks.commitOrder(context, task, Map.of("START_ADDRESS", "南门", "START_LAT", "39.9", "START_LNG", "116.4",
                "END_ADDRESS", "北京南站", "END_LAT", "39.865", "END_LNG", "116.378",
                "VEHICLE_TYPE", "1", "IS_RESERVATION", "0", "IS_EXPEDITED", "0"), null);
        ChatTask draft = tasks.get(userId, chatId, context.taskId());
        Map<String, String> fields = new LinkedHashMap<>(draft.state());
        fields.putAll(Map.of("EST_PRICE", "20.00", "EST_DISTANCE_KM", "5", "EST_TIME", "600", "ReadyforConfirm", "true"));
        tasks.commitOrder(context, draft, fields, null);
        return context;
    }

    private synchronized List<?> query(String sql, RowMapper<?> mapper, Object[] arguments) throws SQLException {
        List<Map<String, Object>> selected;
        if (sql.contains("JOIN sys_messages")) {
            String taskId = (String) arguments[0], chatId = (String) arguments[1];
            long after = ((Number) arguments[2]).longValue();
            int limit = ((Number) arguments[3]).intValue();
            selected = messages.entrySet().stream().filter(entry -> entry.getKey() > after
                    && links.getOrDefault(taskId, Set.of()).contains(entry.getKey()) && chatId.equals(chats.get(entry.getKey())))
                    .limit(limit).map(entry -> Map.<String, Object>of("1", entry.getKey(), "2", parser.parse(entry.getValue()))).toList();
        } else if (sql.contains("WHERE task_id=?")) {
            Map<String, Object> row = rows.get(arguments[0]);
            selected = row != null && Objects.equals(row.get("user_id"), arguments[1]) && Objects.equals(row.get("chat_id"), arguments[2])
                    ? List.of(row) : List.of();
        } else {
            List<Map<String, Object>> matches = rows.values().stream()
                    .filter(row -> Objects.equals(row.get("user_id"), arguments[0]) && Objects.equals(row.get("chat_id"), arguments[1]))
                    .filter(row -> !sql.contains("AND intent=?") || Objects.equals(row.get("intent"), arguments[2]))
                    .filter(row -> !sql.contains("AND open_order=1") || Objects.equals(row.get("open_order"), 1))
                    .sorted(Comparator.<Map<String, Object>>comparingLong(row -> ((Number) row.get("updated_at")).longValue()).reversed())
                    .toList();
            int limit = sql.endsWith("LIMIT 1") ? 1 : ((Number) arguments[2]).intValue();
            selected = matches.stream().limit(limit).toList();
        }
        List<Object> result = new ArrayList<>();
        for (Map<String, Object> row : selected) result.add(mapper.mapRow(resultSet(row), result.size()));
        return result;
    }

    /** 只实现生产任务存储使用的固定查询；未知语句立即失败，避免夹具静默掩盖新增路径。 */
    private synchronized List<String> strings(String sql, Object[] arguments) {
        if (sql.startsWith("SELECT state_json")) {
            Map<String, Object> row = rows.get(arguments[0]);
            return row != null && Objects.equals(row.get("revision"), arguments[1]) ? List.of((String) row.get("state_json")) : List.of();
        }
        if (sql.contains("confirmation_id=?")) return rows.values().stream()
                .filter(row -> Objects.equals(row.get("user_id"), arguments[0]) && Objects.equals(row.get("chat_id"), arguments[1])
                        && Objects.equals(row.get("confirmation_id"), arguments[2]) && "WAITING_CONFIRMATION".equals(row.get("status"))
                        && row.get("pending_call_id") != null && !Boolean.TRUE.equals(row.get("quarantined")))
                .map(row -> (String) row.get("task_id")).toList();
        if (sql.startsWith("SELECT chat_id")) return rows.values().stream()
                .filter(row -> Objects.equals(row.get("user_id"), arguments[0]) && Objects.equals(row.get("open_order"), 1))
                .sorted(Comparator.<Map<String, Object>>comparingLong(row -> ((Number) row.get("updated_at")).longValue()).reversed())
                .limit(1).map(row -> (String) row.get("chat_id")).toList();
        if (sql.startsWith("SELECT task_id FROM sys_chat_task WHERE chat_id=?")) return rows.values().stream()
                .filter(row -> Objects.equals(row.get("chat_id"), arguments[0])).map(row -> (String) row.get("task_id")).toList();
        throw new AssertionError("未覆盖的任务查询：" + sql);
    }

    private synchronized int update(String sql, Object[] arguments) {
        if (sql.contains("sys_ride_order_")) return updateCreation(sql, arguments);
        if (sql.startsWith("INSERT INTO sys_chat_task(")) {
            Map<String, Object> row = new HashMap<>();
            row.put("task_id", arguments[0]); row.put("chat_id", arguments[1]); row.put("user_id", arguments[2]);
            row.put("intent", arguments[3]); row.put("reference_task_id", arguments[4]); row.put("open_order", arguments[5]);
            row.put("state_json", "{}"); row.put("status", "ACTIVE"); row.put("revision", 0L);
            row.put("draft_revision", 0L); row.put("history_revision", 0L); row.put("quarantined", false);
            row.put("updated_at", ++timestamp);
            rows.put((String) arguments[0], row);
            return 1;
        }
        if (sql.startsWith("INSERT IGNORE INTO sys_chat_task_message")) {
            return links.computeIfAbsent((String) arguments[0], id -> new LinkedHashSet<>())
                    .add(((Number) arguments[1]).longValue()) ? 1 : 0;
        }
        if (sql.startsWith("DELETE t FROM sys_chat_task_message")) {
            rows.values().stream().filter(row -> Objects.equals(row.get("chat_id"), arguments[0]))
                    .forEach(row -> links.remove(row.get("task_id")));
            return 1;
        }
        if (sql.contains("history_revision=history_revision+1")) {
            rows.values().stream().filter(row -> Objects.equals(row.get("chat_id"), arguments[0])).forEach(row -> {
                increment(row, "history_revision", 1); increment(row, "revision", 1);
                row.put("state_json", "{}"); row.put("confirmation_id", null); row.put("pending_call_id", null);
                row.put("approved_revision", null); row.put("open_order", null);
                row.put("status", row.get("order_id") == null ? "CANCELLED" : "COMPLETED");
            });
            return 1;
        }
        Map<String, Object> row = Objects.requireNonNull(rows.get(arguments[arguments.length - 1]), "任务不存在");
        row.put("updated_at", ++timestamp);
        if (sql.startsWith("UPDATE sys_chat_task SET state_json=?")) {
            row.put("state_json", arguments[0]); increment(row, "revision", 1); row.put("draft_revision", arguments[1]);
            row.put("confirmation_id", arguments[2]); row.put("approved_revision", arguments[3]); row.put("order_id", arguments[4]);
            row.put("status", arguments[5]); row.put("open_order", arguments[6]);
        } else if (sql.startsWith("UPDATE sys_chat_task SET status='WAITING_CONFIRMATION'")) {
            row.put("status", "WAITING_CONFIRMATION"); row.put("confirmation_id", arguments[0]);
            row.put("pending_call_id", arguments[1]); row.put("approved_revision", null);
        } else if (sql.startsWith("UPDATE sys_chat_task SET status='ACTIVE'")) {
            row.put("status", "ACTIVE"); row.put("confirmation_id", null); row.put("pending_call_id", null);
            row.put("approved_revision", arguments[0]); row.put("state_json", arguments[1]);
            increment(row, "revision", 1); increment(row, "draft_revision", ((Number) arguments[2]).longValue());
        } else if (sql.startsWith("UPDATE sys_chat_task SET status='CANCELLED'")) {
            row.put("status", "CANCELLED"); row.put("open_order", null); row.put("confirmation_id", null);
            row.put("pending_call_id", null); row.put("approved_revision", null);
        } else if (sql.contains("SET quarantined=")) {
            row.put("quarantined", sql.contains("SET quarantined=1"));
        } else if (sql.contains("SET status='COMPLETED'")) {
            row.put("status", "COMPLETED");
        } else if (!sql.contains("SET updated_at=")) {
            throw new AssertionError("未覆盖的任务写入：" + sql);
        }
        return 1;
    }

    private int updateCreation(String sql, Object[] a) {
        if (sql.startsWith("UPDATE sys_ride_order_id_sequence")) { nextOrderId = ((Number) a[0]).longValue(); return 1; }
        if (sql.startsWith("INSERT IGNORE INTO sys_ride_order_creation(")) {
            String key = a[0] + "/" + a[1];
            if (creations.containsKey(key)) return 0;
            Map<String, Object> row = new HashMap<>();
            row.put("request_hash", a[2]); row.put("owner_key", a[3]);
            row.put("lease", System.currentTimeMillis() + ((Number) a[4]).longValue() * 1000);
            creations.put(key, row); return 1;
        }
        if (sql.startsWith("UPDATE sys_ride_order_creation SET order_id=")) {
            Map<String, Object> row = creations.get(a[1] + "/" + a[2]);
            row.put("order_id", a[0]); row.put("owner_key", null); row.put("lease", null); return 1;
        }
        if (sql.startsWith("UPDATE sys_ride_order_creation SET owner_key=?")) {
            Map<String, Object> row = creations.get(a[2] + "/" + a[3]);
            row.put("owner_key", a[0]); row.put("lease", System.currentTimeMillis() + ((Number) a[1]).longValue() * 1000); return 1;
        }
        if (sql.startsWith("UPDATE sys_ride_order_creation SET owner_key=NULL")) {
            Map<String, Object> row = creations.get(a[0] + "/" + a[1]);
            if (row == null || row.get("order_id") != null || !Objects.equals(row.get("owner_key"), a[2])) return 0;
            row.put("owner_key", null); row.put("lease", null); return 1;
        }
        if (sql.startsWith("INSERT INTO sys_ride_order_creation_outbox")) {
            Long id = ((Number) a[0]).longValue();
            if (outbox.containsKey(id)) throw new org.springframework.dao.DuplicateKeyException("重复发布待办");
            Map<String, Object> row = new HashMap<>();
            row.put("order_id", id); row.put("accept_deadline_ms", a[1]); row.put("delivered", false); row.put("attempts", 0);
            outbox.put(id, row); return 1;
        }
        if (sql.startsWith("INSERT INTO sys_ride_order_timeout(")) {
            long id = ((Number) a[0]).longValue();
            Map<String, Object> previous = timeouts.get(id);
            Map<String, Object> row = new HashMap<>();
            row.put("order_id", id); row.put("deadline_ms", a[1]);
            row.put("generation", previous == null ? 1L : ((Number) previous.get("generation")).longValue() + 1);
            timeouts.put(id, row); return 1;
        }
        if (sql.startsWith("UPDATE sys_ride_order_creation_outbox SET owner_key=")) {
            Map<String, Object> row = outbox.get(((Number) a[1]).longValue());
            row.put("owner_key", a[0]); row.put("lease", System.currentTimeMillis() + 30000);
            row.put("attempts", ((Number) row.get("attempts")).intValue() + 1); return 1;
        }
        if (sql.startsWith("UPDATE sys_ride_order_creation_outbox SET delivered=")) {
            Map<String, Object> row = outbox.get(((Number) a[0]).longValue());
            if (!Objects.equals(row.get("owner_key"), a[1])) return 0;
            row.put("delivered", true); row.put("owner_key", null); row.put("lease", null); return 1;
        }
        throw new AssertionError("未覆盖的创建写入：" + sql);
    }

    private void increment(Map<String, Object> row, String key, long by) {
        row.put(key, ((Number) row.get(key)).longValue() + by);
    }

    /** RowMapper 仍执行生产列名与类型映射，夹具不直接构造业务任务快照。 */
    private ResultSet resultSet(Map<String, Object> row) throws SQLException {
        ResultSet result = mock(ResultSet.class);
        when(result.getString(anyString())).thenAnswer(invocation -> Objects.toString(row.get(invocation.getArgument(0)), null));
        when(result.getString(anyInt())).thenAnswer(invocation -> Objects.toString(row.get(String.valueOf(invocation.<Integer>getArgument(0))), null));
        when(result.getLong(anyString())).thenAnswer(invocation -> ((Number) row.get(invocation.getArgument(0))).longValue());
        when(result.getLong(anyInt())).thenAnswer(invocation -> ((Number) row.get(String.valueOf(invocation.<Integer>getArgument(0)))).longValue());
        when(result.getBoolean(anyString())).thenAnswer(invocation -> Boolean.TRUE.equals(row.get(invocation.getArgument(0))));
        when(result.getObject(anyString(), eq(Long.class))).thenAnswer(invocation -> row.get(invocation.getArgument(0)));
        return result;
    }

    /** 真实 Spring 同步回调加可回滚资源，使确认、工具日志和任务关联能够验证同事务语义。 */
    public final class TestTransactionManager extends AbstractPlatformTransactionManager {
        private final ThreadLocal<Tx> active = new ThreadLocal<>();
        private final ReentrantLock transactionLock = new ReentrantLock();
        public boolean failNextCommit;
        private final class Tx implements SmartTransactionObject {
            Map<String, Map<String, Object>> oldRows;
            Map<Long, Message> oldMessages;
            Map<Long, String> oldChats;
            Map<String, Set<Long>> oldLinks;
            Map<String, Map<String, Object>> oldCreations;
            Map<Long, RideOrder> oldOrders;
            Map<Long, Map<String, Object>> oldOutbox;
            Map<Long, Map<String, Object>> oldTimeouts;
            long oldNextId;
            boolean rollbackOnly;
            @Override public boolean isRollbackOnly() { return rollbackOnly; }
            @Override public void flush() { /* 夹具资源直接写入，不需要额外刷新。 */ }
        }
        @Override protected Object doGetTransaction() { return active.get() == null ? new Tx() : active.get(); }
        @Override protected boolean isExistingTransaction(Object transaction) { return active.get() == transaction; }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {
            transactionLock.lock();
            Tx tx = (Tx) transaction;
            synchronized (ChatTaskTestDatabase.this) {
                tx.oldRows = new LinkedHashMap<>();
                rows.forEach((id, row) -> tx.oldRows.put(id, new HashMap<>(row)));
                tx.oldMessages = new LinkedHashMap<>(messages); tx.oldChats = new LinkedHashMap<>(chats);
                tx.oldLinks = new LinkedHashMap<>();
                links.forEach((id, ids) -> tx.oldLinks.put(id, new LinkedHashSet<>(ids)));
                tx.oldCreations = new LinkedHashMap<>();
                creations.forEach((id, row) -> tx.oldCreations.put(id, new HashMap<>(row)));
                tx.oldOrders = new LinkedHashMap<>(orders);
                tx.oldOutbox = new LinkedHashMap<>();
                outbox.forEach((id, row) -> tx.oldOutbox.put(id, new HashMap<>(row)));
                tx.oldTimeouts = new LinkedHashMap<>();
                timeouts.forEach((id, row) -> tx.oldTimeouts.put(id, new HashMap<>(row)));
                tx.oldNextId = nextOrderId;
            }
            active.set(tx);
        }
        @Override protected void doCommit(DefaultTransactionStatus status) {
            if (failNextCommit) {
                failNextCommit = false;
                throw new TransactionSystemException("模拟任务提交结果未知");
            }
        }
        @Override protected void doRollback(DefaultTransactionStatus status) {
            Tx tx = (Tx) status.getTransaction();
            synchronized (ChatTaskTestDatabase.this) {
                rows.clear(); rows.putAll(tx.oldRows); messages.clear(); messages.putAll(tx.oldMessages);
                chats.clear(); chats.putAll(tx.oldChats); links.clear(); links.putAll(tx.oldLinks);
                creations.clear(); creations.putAll(tx.oldCreations);
                orders.clear(); orders.putAll(tx.oldOrders);
                outbox.clear(); outbox.putAll(tx.oldOutbox);
                timeouts.clear(); timeouts.putAll(tx.oldTimeouts);
                nextOrderId = tx.oldNextId;
            }
        }
        @Override protected void doSetRollbackOnly(DefaultTransactionStatus status) { ((Tx) status.getTransaction()).rollbackOnly = true; }
        @Override protected void doCleanupAfterCompletion(Object transaction) { active.remove(); transactionLock.unlock(); }
    }
}
