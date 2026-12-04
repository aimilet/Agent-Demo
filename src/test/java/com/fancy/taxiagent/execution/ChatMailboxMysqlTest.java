/** 可选真实 MySQL 测试：仅在明确授权的临时服务器上创建随机隔离库，验证 SQL 行锁、代次和确认事务。 */
package com.fancy.taxiagent.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.MessageParser;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.mapper.RideOrderMapper;
import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.service.base.OrderCreationStore;
import com.fancy.taxiagent.service.base.OrderIdAllocator;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "TAXIAGENT_MAILBOX_TEST_MYSQL_URL", matches = "jdbc:mysql:.*")
class ChatMailboxMysqlTest {
    private static final String schema = "taxi_mailbox_test_" + UUID.randomUUID().toString().replace("-", "");
    private static DriverManagerDataSource server;
    private static DataSource database;
    private static boolean created;

    /** 显式 DDL 授权后才建立独立测试库，连接地址中的现有业务库不会被创建或清理。 */
    @BeforeAll
    static void prepareDatabase() throws Exception {
        Assumptions.assumeTrue("YES".equals(System.getenv("TAXIAGENT_MAILBOX_TEST_ALLOW_DDL")));
        String url = System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_URL");
        if (url.length() > 2048 || url.contains("@") || url.matches("(?i).*[?&](user|password)=.*"))
            throw new IllegalArgumentException("测试 URL 不允许包含账号口令");
        String user = Objects.requireNonNull(System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_USER"), "需要临时数据库测试账号");
        server = new DriverManagerDataSource(url, user, Objects.requireNonNullElse(System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_PASSWORD"), ""));
        new JdbcTemplate(server).execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4");
        created = true;
        database = new AbstractDataSource() {
            @Override public Connection getConnection() throws SQLException {
                Connection connection = server.getConnection(); connection.setCatalog(schema); return connection;
            }
            @Override public Connection getConnection(String username, String password) throws SQLException {
                Connection connection = server.getConnection(username, password); connection.setCatalog(schema); return connection;
            }
        };
        JdbcTemplate jdbc = new JdbcTemplate(database);
        jdbc.execute("CREATE TABLE sys_chat(chat_id CHAR(36) NOT NULL PRIMARY KEY,user_id BIGINT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        jdbc.execute("CREATE TABLE sys_messages(id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,chat_id VARCHAR(36) NOT NULL,message_text MEDIUMTEXT NOT NULL) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        jdbc.execute("CREATE TABLE sys_chat_tool_repsonse(id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,chat_id VARCHAR(36),call_id VARCHAR(128),response MEDIUMTEXT) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        String migration = Files.readString(Path.of("src/main/resources/sql/migrations/V20261103_01_chat_mailbox.sql"));
        for (String statement : migration.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        String taskMigration = Files.readString(Path.of("src/main/resources/sql/migrations/V20261103_02_chat_tasks.sql"));
        for (String statement : taskMigration.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        String init = Files.readString(Path.of("src/main/resources/sql/init.sql"));
        int orderTable = init.indexOf("CREATE TABLE `sys_ride_order`");
        if (orderTable < 0) throw new IllegalStateException("初始化脚本缺少订单表");
        jdbc.execute(init.substring(orderTable, init.indexOf(';', orderTable) + 1));
        int ticketTable = init.indexOf("CREATE TABLE `sys_ticket`");
        if (ticketTable < 0) throw new IllegalStateException("初始化脚本缺少工单表");
        jdbc.execute(init.substring(ticketTable, init.indexOf(';', ticketTable) + 1));
        String creationMigration = Files.readString(Path.of("src/main/resources/sql/migrations/V20261103_03_order_creation.sql"));
        for (String statement : creationMigration.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        String coordinationMigration = Files.readString(Path.of("src/main/resources/sql/migrations/V20261103_04_agent_coordination.sql"));
        for (String statement : coordinationMigration.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        String businessMigration = Files.readString(Path.of("src/main/resources/sql/migrations/V20261103_06_business_consistency.sql"));
        for (String statement : businessMigration.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
    }

    /** 只清理本次随机生成的库，不操作 URL 指向的业务库。 */
    @AfterAll
    static void dropDatabase() {
        if (created) new JdbcTemplate(server).execute("DROP DATABASE `" + schema + "`");
    }

    /** 不共享 Java 锁的两个存储实例，仍然只能领取同一个会话的一个活动请求。 */
    @Test
    void databaseLocksPermitOnlyOneClaimAcrossInstances() throws Exception {
        MySqlChatMailboxStore first = store(), second = store();
        String chat = id();
        String one = id(), two = id();
        first.enqueue(command(one, chat, ChatMailboxStore.Kind.CHAT, null), 32);
        second.enqueue(command(two, chat, ChatMailboxStore.Kind.CHAT, null), 32);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Optional<ChatMailboxStore.Claim>> a = workers.submit(() -> { start.await(); return first.claim(chat, "a", 30, 600); });
            Future<Optional<ChatMailboxStore.Claim>> b = workers.submit(() -> { start.await(); return second.claim(chat, "b", 30, 600); });
            start.countDown();
            List<Optional<ChatMailboxStore.Claim>> claims = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertThat(claims.stream().filter(Optional::isPresent).count()).isEqualTo(1);
            assertThat(first.find("1", two).orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.QUEUED);
        } finally { workers.shutdownNow(); }
    }

    /** 数据库租约过期并领取新代次之后，旧实例无法提交新的状态或事件。 */
    @Test
    void staleEpochCannotWriteAfterDatabaseTakeover() {
        MySqlChatMailboxStore first = store(), second = store();
        String chat = id(), one = id(), two = id();
        first.enqueue(command(one, chat, ChatMailboxStore.Kind.CHAT, null), 32);
        var old = first.claim(chat, "old", 30, 600).orElseThrow();
        first.enqueue(command(two, chat, ChatMailboxStore.Kind.CHAT, null), 32);
        new JdbcTemplate(database).update("UPDATE sys_chat_mailbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE chat_id=?", chat);
        var next = second.claim(chat, "next", 30, 600).orElseThrow();
        AtomicInteger writes = new AtomicInteger();
        assertThat(next.epoch()).isGreaterThan(old.epoch());
        assertThatThrownBy(() -> first.guarded(old, false, writes::incrementAndGet)).isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> first.appendEvents(old, List.of(AgentEvent.message("迟到")), 4096)).isInstanceOf(MailboxException.class);
        assertThat(writes).hasValue(0);
    }

    /** 确认暂停、消费和终态事件使用真实事务，重连和重试不再生成第二条执行。 */
    @Test
    void confirmationAndEventReplayRemainConsistentInDatabase() {
        MySqlChatMailboxStore first = store(), second = store();
        String chat = id(), quote = id(), accept = id();
        var command = command(quote, chat, ChatMailboxStore.Kind.CHAT, null);
        first.enqueue(command, 32); second.enqueue(command, 32);
        var claim = first.claim(chat, "owner", 30, 600).orElseThrow();
        ChatTaskStore tasks = taskStore();
        TaskContext task = first.guarded(claim, false, () -> {
            TaskContext bound = tasks.bind("1", chat, quote, ChatIntent.ORDER, TaskAction.CONTINUE, null, null, null);
            first.bindTask(claim, bound);
            tasks.commitOrder(bound, tasks.get("1", chat, bound.taskId()), Map.of("EST_PRICE", "20", "EST_DISTANCE_KM", "5",
                    "EST_TIME", "600", "ReadyforConfirm", "true"), null);
            tasks.publishConfirmation(bound, quote, "notify");
            first.appendEvents(claim, List.of(AgentEvent.comfirm("报价")), 4096);
            first.finish(claim, ChatMailboxStore.Status.WAITING_CONFIRMATION, null, quote, false);
            return bound;
        });
        second.enqueue(command(accept, chat, ChatMailboxStore.Kind.RESUME, quote), 32);
        var feedback = second.claim(chat, "owner", 30, 600).orElseThrow();
        second.guarded(feedback, false, () -> {
            TaskContext bound = tasks.bind("1", chat, accept, ChatIntent.ORDER, TaskAction.CONFIRM, task.taskId(), null, quote);
            second.bindTask(feedback, bound);
            tasks.acceptFeedback(bound, "确认");
            second.consumeConfirmation(feedback);
            return null;
        });
        assertThatThrownBy(() -> first.enqueue(command(id(), chat, ChatMailboxStore.Kind.RESUME, quote), 32)).isInstanceOf(MailboxException.class);
        second.finish(feedback, ChatMailboxStore.Status.COMPLETED, null, null, false);
        var page = first.page("1", quote, 0, 64);
        assertThat(page.request().status()).isEqualTo(ChatMailboxStore.Status.WAITING_CONFIRMATION);
        assertThat(page.events()).filteredOn(event -> event.value().type().equals("confirm")).hasSize(1);
    }

    /** 现有会话 ID 的数据库规范值用于所有执行键，客户端大小写不同也不能形成并发别名。 */
    @Test
    void storedSessionIdentityAndOpaqueRequestIdsArePreserved() {
        MySqlChatMailboxStore first = store(), second = store();
        String chat = "C" + id().substring(1), one = "R" + id().substring(1), two = one.toLowerCase(Locale.ROOT);
        new JdbcTemplate(database).update("INSERT INTO sys_chat(chat_id,user_id) VALUES(?,1)", chat);
        first.enqueue(command(one, chat.toLowerCase(Locale.ROOT), ChatMailboxStore.Kind.CHAT, null), 32);
        second.enqueue(command(two, chat, ChatMailboxStore.Kind.CHAT, null), 32);
        assertThat(first.find("1", one).orElseThrow().command().chatId()).isEqualTo(chat);
        assertThat(second.find("1", two).orElseThrow().command().chatId()).isEqualTo(chat);
        assertThat(first.find("1", one).orElseThrow().id()).isNotEqualTo(second.find("1", two).orElseThrow().id());
        assertThat(first.claim(chat, "first", 30, 600)).isPresent();
        assertThat(second.claim(chat, "second", 30, 600)).isEmpty();
    }

    /** 真实唯一索引与行锁共同裁决同键并发；提交后任何实例都复用同一订单号。 */
    @Test
    void creationKeyIsUniqueAcrossDatabaseClients() throws Exception {
        OrderCreationStore first = creationStore(), second = creationStore();
        String key = "api_" + id();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<com.fancy.taxiagent.domain.dto.PreparedOrderCreation>> futures = new ArrayList<>();
            for (OrderCreationStore store : List.of(first, second)) futures.add(workers.submit(() -> {
                start.await();
                try { return store.claim("1", key, "a".repeat(64)); }
                catch (com.fancy.taxiagent.exception.BusinessException conflict) { assertThat(conflict.getCode()).isEqualTo(409); return null; }
            }));
            start.countDown();
            List<com.fancy.taxiagent.domain.dto.PreparedOrderCreation> claims = new ArrayList<>();
            for (var future : futures) { var claim = future.get(10, TimeUnit.SECONDS); if (claim != null) claims.add(claim); }
            assertThat(claims).hasSize(1);
            long orderId = new OrderIdAllocator(database, new DataSourceTransactionManager(database)).nextId();
            String result = first.commit(claims.getFirst().prepared(order(orderId)));
            assertThat(second.commit(second.claim("1", key, "a".repeat(64)))).isEqualTo(result);
            JdbcTemplate jdbc = new JdbcTemplate(database);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_ride_order WHERE order_id=?", Integer.class, orderId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_ride_order_creation_outbox WHERE order_id=?", Integer.class, orderId)).isEqualTo(1);
        } finally { workers.shutdownNow(); }
    }

    /** 创建和任务共用真实数据源事务，任务拒绝旧状态时订单、幂等结果与 outbox 全部回滚。 */
    @Test
    void databaseRollbackCoversOrderAndTaskResult() {
        var store = creationStore(); String key = "api_" + id(), chat = id();
        var prepared = store.claim("1", key, "b".repeat(64));
        ChatTaskStore tasks = taskStore();
        TaskContext task = tasks.bind("1", chat, id(), ChatIntent.ORDER, TaskAction.NEW, null, null, null);
        ChatTask before = tasks.get("1", chat, task.taskId());
        long orderId = new OrderIdAllocator(database, new DataSourceTransactionManager(database)).nextId();
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        assertThatThrownBy(() -> transaction.execute(status -> {
            store.commit(prepared.prepared(order(orderId)));
            // 没有用户确认，生产任务存储拒绝提交该创建引用。
            tasks.commitOrder(task, before, before.state(), Long.toString(orderId));
            return null;
        })).isInstanceOf(MailboxException.class);
        JdbcTemplate jdbc = new JdbcTemplate(database);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_ride_order WHERE order_id=?", Integer.class, orderId)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM sys_ride_order_creation_outbox WHERE order_id=?", Integer.class, orderId)).isZero();
        assertThat(jdbc.queryForObject("SELECT order_id FROM sys_ride_order_creation WHERE user_id=1 AND creation_key=?", Long.class, key)).isNull();
        assertThat(tasks.get("1", chat, task.taskId()).orderId()).isNull();
    }

    /** 租约失效收尾覆盖全部子绑定，不能只隔离内部协调任务。 */
    @Test
    void expiredCompoundRequestQuarantinesAndSettlesAllChildren() throws Exception {
        MySqlChatMailboxStore first = store(), second = store(); ChatTaskStore tasks = taskStore();
        String chat = id(), request = id();
        first.enqueue(command(request, chat, ChatMailboxStore.Kind.CHAT, null), 32);
        var claim = first.claim(chat, "owner", 30, 600).orElseThrow();
        List<TaskContext> children = first.guarded(claim, false, () -> {
            TaskContext parent = tasks.bind("1", chat, request, ChatIntent.COORDINATOR, TaskAction.QUERY, null, null, null);
            first.bindTask(claim, parent);
            List<TaskContext> bound = List.of(tasks.bind("1", chat, request, ChatIntent.WEATHER, TaskAction.QUERY, null, null, null),
                    tasks.bind("1", chat, request, ChatIntent.RULES, TaskAction.QUERY, null, null, null));
            first.bindChildren(claim, "{\"steps\":[]}", bound); return bound;
        });
        for (int index = 0; index < children.size(); index++) first.startChild(claim, index, children.get(index));
        first.beginCritical(claim);
        new JdbcTemplate(database).update("UPDATE sys_chat_mailbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE chat_id=?", chat);
        assertThat(second.claim(chat, "other", 30, 600)).isEmpty();
        for (TaskContext child : children) assertThat(tasks.get("1", chat, child.taskId()).quarantined()).isTrue();
        assertThat(first.page("1", request, 0, 256).events()).filteredOn(event -> event.value().type().equals("task_run")).hasSize(2);
        first.endCritical(claim, true);
        for (TaskContext child : children) assertThat(tasks.get("1", chat, child.taskId()).quarantined()).isFalse();
    }

    /** 两个存储实例同时扣共享额度，数据库原子预留最多允许一个模型派发。 */
    @Test
    void concurrentBudgetReservationsCannotOverspend() throws Exception {
        MySqlChatMailboxStore first = store(), second = store(); String chat = id(), request = id();
        first.enqueue(command(request, chat, ChatMailboxStore.Kind.CHAT, null), 32);
        var claim = first.claim(chat, "owner", 30, 600).orElseThrow();
        ExecutorService workers = Executors.newFixedThreadPool(2); CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (var store : List.of(first, second)) futures.add(workers.submit(() -> {
                start.await();
                try { store.reserveBudget(claim, 100, 100, 1, 0, 1000, 1000, 1, 1); return true; }
                catch (MailboxException exceeded) { return false; }
            }));
            start.countDown(); int accepted = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) accepted++;
            assertThat(accepted).isEqualTo(1);
            assertThat(new JdbcTemplate(database).queryForObject("SELECT model_calls FROM sys_chat_mailbox_request WHERE id=?", Integer.class, claim.request().id())).isEqualTo(1);
        } finally { workers.shutdownNow(); }
    }

    /** 实际订单插入由 JDBC 写入隔离测试库，Mapper 替身仅承担 MyBatis 适配，不替换数据库事务。 */
    private OrderCreationStore creationStore() {
        JdbcTemplate jdbc = new JdbcTemplate(database); RideOrderMapper mapper = mock(RideOrderMapper.class);
        when(mapper.insert(org.mockito.ArgumentMatchers.any(RideOrder.class))).thenAnswer(invocation -> {
            RideOrder order = invocation.getArgument(0);
            return jdbc.update("INSERT INTO sys_ride_order(order_id,user_id,start_address,start_lat,start_lng,end_address,end_lat,end_lng,create_time) VALUES(?,?,?,?,?,?,?,?,?)",
                    order.getOrderId(), order.getUserId(), "南门", order.getStartLat(), order.getStartLng(), "北京南站", order.getStartLat(), order.getStartLng(), order.getCreateTime());
        });
        OrderCreationStore store = new OrderCreationStore(database, new DataSourceTransactionManager(database), mapper, new RideOrderTimeoutProperties());
        store.afterPropertiesSet(); return store;
    }
    private RideOrder order(long id) {
        return RideOrder.builder().orderId(id).userId(1L).createTime(LocalDateTime.now()).orderStatus(10).isDeleted(0)
                .startLat(new BigDecimal("39.9")).startLng(new BigDecimal("116.4")).build();
    }

    /** 每个实例有自己的 JdbcTemplate 和事务管理器，只共享测试库。 */
    private MySqlChatMailboxStore store() {
        MySqlChatMailboxStore store = new MySqlChatMailboxStore(database, new DataSourceTransactionManager(database), new ObjectMapper(), taskStore());
        store.afterPropertiesSet(); return store;
    }
    @SuppressWarnings("unchecked")
    private ChatTaskStore taskStore() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        return new MySqlChatTaskStore(database, new DataSourceTransactionManager(database), new ObjectMapper(), redis, new MessageParser());
    }
    private ChatMailboxStore.Command command(String request, String chat, ChatMailboxStore.Kind kind, String confirmation) {
        return new ChatMailboxStore.Command(request, chat, "1", "测试消息", kind, confirmation, null, null);
    }
    private String id() { return UUID.randomUUID().toString(); }
}
