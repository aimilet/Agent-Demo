/** 可选真实 MySQL：在授权的随机隔离库验证司机占用、超时租约、工单事务与真实账号/工单分页。 */
package com.fancy.taxiagent.business;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.domain.dto.AdminUserPageReqDTO;
import com.fancy.taxiagent.domain.dto.SupportUserPageReqDTO;
import com.fancy.taxiagent.domain.dto.TicketQueryReqDTO;
import com.fancy.taxiagent.exception.BusinessException;
import com.fancy.taxiagent.mapper.TicketMapper;
import com.fancy.taxiagent.mapper.UserAuthMapper;
import com.fancy.taxiagent.service.base.*;
import com.fancy.taxiagent.service.impl.TicketServiceImpl;
import com.fancy.taxiagent.service.impl.UserServiceImpl;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import javax.sql.DataSource;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "TAXIAGENT_MAILBOX_TEST_MYSQL_URL", matches = "jdbc:mysql:.*")
class BusinessMysqlTest {
    private static final String schema = "taxi_business_test_" + UUID.randomUUID().toString().replace("-", "");
    private static DriverManagerDataSource server;
    private static DataSource database;
    private static SqlSessionTemplate sessions;
    private static boolean created;

    /** DDL 授权只用于随机测试库，连接 URL 指向的原数据库不执行创建或清理。 */
    @BeforeAll static void prepare() throws Exception {
        Assumptions.assumeTrue("YES".equals(System.getenv("TAXIAGENT_MAILBOX_TEST_ALLOW_DDL")));
        String url = System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_URL");
        if (url.length() > 2048 || url.contains("@") || url.matches("(?i).*[?&](user|password)=.*"))
            throw new IllegalArgumentException("测试 URL 不能内嵌账号口令");
        server = new DriverManagerDataSource(url, Objects.requireNonNull(System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_USER")),
                Objects.requireNonNullElse(System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_PASSWORD"), ""));
        new JdbcTemplate(server).execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4");
        created = true;
        database = new AbstractDataSource() {
            @Override public Connection getConnection() throws SQLException { Connection c = server.getConnection(); c.setCatalog(schema); return c; }
            @Override public Connection getConnection(String user, String password) throws SQLException { Connection c = server.getConnection(user, password); c.setCatalog(schema); return c; }
        };
        JdbcTemplate jdbc = new JdbcTemplate(database);
        String init = Files.readString(Path.of("src/main/resources/sql/init.sql"));
        for (String table : List.of("sys_ride_order", "sys_ticket", "sys_user")) {
            int start = init.indexOf("CREATE TABLE `" + table + "`");
            if (start < 0) throw new IllegalStateException("测试缺少业务表定义");
            jdbc.execute(init.substring(start, init.indexOf(';', start) + 1));
        }
        String migration = Files.readString(Path.of("src/main/resources/sql/migrations/V20261103_06_business_consistency.sql"));
        for (String statement : migration.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(database);
        factory.setConfiguration(configuration);
        var sqlSessions = Objects.requireNonNull(factory.getObject());
        configuration.addMapper(UserAuthMapper.class);
        configuration.addMapper(TicketMapper.class);
        sessions = new SqlSessionTemplate(sqlSessions);
    }
    /** 清理只使用本次生成的安全库名。 */
    @AfterAll static void cleanup() { if (created) new JdbcTemplate(server).execute("DROP DATABASE `" + schema + "`"); }

    /** 两个真实连接对不同订单抢同一司机，只有一个事务能够提交占用。 */
    @Test void driverPrimaryKeyAllowsOnlyOneOrderAcrossInstances() throws Exception {
        long one = number(), two = number(), driver = number(); seedOrder(one); seedOrder(two);
        DriverOrderStore a = driverStore(), b = driverStore(); var queue = queue(); var workers = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> attempts = new ArrayList<>();
            for (var entry : Map.of(one, a, two, b).entrySet()) attempts.add(workers.submit(() -> {
                start.await();
                try { entry.getValue().transaction(Long.toString(entry.getKey()), () -> {
                    entry.getValue().reserve(Long.toString(driver), Long.toString(entry.getKey()));
                    new JdbcTemplate(database).update("UPDATE sys_ride_order SET order_status=20,driver_id=? WHERE order_id=? AND order_status=10", driver, entry.getKey());
                    queue.scheduleAtMillis(Long.toString(entry.getKey()), System.currentTimeMillis() + 3600000); return null;
                }); return true; }
                catch (BusinessException busy) { assertThat(busy.getCode()).isEqualTo(409); return false; }
            }));
            start.countDown(); int accepted = 0;
            for (var attempt : attempts) if (attempt.get(10, TimeUnit.SECONDS)) accepted++;
            assertThat(accepted).isEqualTo(1);
            assertThat(new JdbcTemplate(database).queryForObject("SELECT COUNT(*) FROM sys_ride_order WHERE driver_id=? AND order_status=20", Integer.class, driver)).isEqualTo(1);
        } finally { workers.shutdownNow(); }
    }
    /** 真实事务回滚覆盖占用、订单状态和超时任务。 */
    @Test void orderDriverAndDeadlineRollbackTogether() {
        long id = number(), driver = number(); seedOrder(id); var store = driverStore(); var queue = queue();
        assertThatThrownBy(() -> store.transaction(Long.toString(id), () -> {
            store.reserve(Long.toString(driver), Long.toString(id));
            new JdbcTemplate(database).update("UPDATE sys_ride_order SET order_status=20,driver_id=? WHERE order_id=?", driver, id);
            queue.scheduleAtMillis(Long.toString(id), 0); throw new IllegalStateException("模拟回滚");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(store.current(Long.toString(driver))).isNull();
        assertThat(new JdbcTemplate(database).queryForObject("SELECT order_status FROM sys_ride_order WHERE order_id=?", Integer.class, id)).isEqualTo(10);
        assertThat(new JdbcTemplate(database).queryForObject("SELECT COUNT(*) FROM sys_ride_order_timeout WHERE order_id=?", Integer.class, id)).isZero();
    }
    /** 领取不删除，过期接管后旧实例的重试、确认和状态写入均不能通过。 */
    @Test void databaseLeaseTakeoverRejectsOldAcknowledgementAndWrite() {
        long id = number(); seedOrder(id); var first = queue(); var second = queue(); first.scheduleAtMillis(Long.toString(id), 0);
        var old = first.claimDue(1).getFirst();
        new JdbcTemplate(database).update("UPDATE sys_ride_order_timeout SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE order_id=?", id);
        var current = second.claimDue(1).getFirst();
        first.acknowledge(old); first.retry(old);
        assertThatThrownBy(() -> driverStore().transaction(Long.toString(id), () -> { first.requireLive(old); return null; })).isInstanceOf(BusinessException.class);
        assertThat(new JdbcTemplate(database).queryForObject("SELECT owner_key FROM sys_ride_order_timeout WHERE order_id=?", String.class, id)).isEqualTo(current.owner());
        second.acknowledge(current);
    }
    /** 工单创建唯一键与版本参与真实事务，失败回滚不留下结果或提前推进索引版本。 */
    @Test void ticketCreationAndPoolRevisionCommitOnceAndRollbackTogether() throws Exception {
        String key = "api_" + UUID.randomUUID().toString(); String ticket = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var first = creationStore(); var second = creationStore(); var versions = new TicketPoolRevisionStore(database);
        long before = versions.current(0); var workers = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
        try {
            List<Future<String>> attempts = new ArrayList<>();
            for (var store : List.of(first, second)) attempts.add(workers.submit(() -> {
                start.await(); return store.create("1", key, "a".repeat(64), () -> {
                    seedTicket(ticket); versions.changed(List.of(0)); return ticket;
                });
            }));
            start.countDown();
            for (var attempt : attempts) assertThat(attempt.get(10, TimeUnit.SECONDS)).isEqualTo(ticket);
            assertThat(versions.current(0)).isEqualTo(before + 1);
        } finally { workers.shutdownNow(); }
        String failingKey = "api_" + UUID.randomUUID().toString(), failingTicket = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        assertThatThrownBy(() -> first.create("1", failingKey, "b".repeat(64), () -> {
            seedTicket(failingTicket); versions.changed(List.of(0)); throw new IllegalStateException("模拟回滚");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(versions.current(0)).isEqualTo(before + 1);
        assertThat(new JdbcTemplate(database).queryForObject("SELECT COUNT(*) FROM sys_ticket WHERE ticket_id=?", Integer.class, failingTicket)).isZero();
    }

    /** 无分页插件的真实服务仍必须计数、限制页长，并在更新时间相同时返回不同且稳定的页。 */
    @Test void userListsReturnRealTotalsAndDistinctBoundedPages() {
        String prefix = "page_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        for (int i = 0; i < 3; i++) seedPagingUser(prefix + i, "SUPPORT", 1, 0);
        seedPagingUser(prefix + "user", "USER", 1, 0);
        seedPagingUser(prefix + "disabled", "SUPPORT", 0, 0);
        seedPagingUser(prefix + "deleted", "SUPPORT", 0, 1);
        // 这两个分页入口仅使用 Mapper，认证、密码和 Redis 业务不参与此隔离测试。
        var service = new UserServiceImpl(sessions.getMapper(UserAuthMapper.class), null, null);
        var support = new SupportUserPageReqDTO(); support.setKeyword(prefix); support.setSize(1);
        var first = service.getSupportUserPage(support); support.setCurrent(2);
        var second = service.getSupportUserPage(support);
        assertThat(first.getTotal()).isEqualTo(3); assertThat(first.getRecords()).hasSize(1);
        assertThat(second.getRecords()).hasSize(1);
        assertThat(second.getRecords().getFirst().getUserId()).isNotEqualTo(first.getRecords().getFirst().getUserId());
        var admin = new AdminUserPageReqDTO(); admin.setUsername(prefix); admin.setSize(1);
        var adminFirst = service.getAdminUserPage(admin); admin.setCurrent(2);
        var adminSecond = service.getAdminUserPage(admin);
        assertThat(adminFirst.getTotal()).isEqualTo(5); assertThat(adminFirst.getRecords()).hasSize(1);
        assertThat(adminSecond.getRecords()).hasSize(1);
        assertThat(adminSecond.getRecords().getFirst().getUserId()).isNotEqualTo(adminFirst.getRecords().getFirst().getUserId());
        admin.setCurrent(1); admin.setDeleted(true);
        assertThat(service.getAdminUserPage(admin).getTotal()).isEqualTo(1);
    }

    /** 用户归属、状态和关键词同时作用于总数及分页；后台 DB 路径不依赖缓存或分页插件。 */
    @Test void ticketListsFilterCountAndPageTheSameRows() {
        String prefix = "分页" + UUID.randomUUID().toString().substring(0, 8);
        for (int i = 0; i < 3; i++) seedPagingTicket(prefix, 1, 3);
        seedPagingTicket(prefix, 2, 3); seedPagingTicket(prefix, 1, 0);
        var service = new TicketServiceImpl(sessions.getMapper(TicketMapper.class), null, null,
                null, null, null, null, null, null);
        var query = new TicketQueryReqDTO(); query.setUserId("1"); query.setKeyword(prefix);
        query.setStatus(3); query.setType(1); query.setSize(1);
        var first = service.getUserTicketPage(query); query.setCurrent(2);
        var second = service.getUserTicketPage(query);
        assertThat(first.getTotal()).isEqualTo(3); assertThat(first.getRecords()).hasSize(1);
        assertThat(second.getRecords()).hasSize(1);
        assertThat(second.getRecords().getFirst().getTicketId()).isNotEqualTo(first.getRecords().getFirst().getTicketId());
        query.setCurrent(1); var adminFirst = service.getAdminTicketPage(query);
        query.setCurrent(2); var adminSecond = service.getAdminTicketPage(query);
        assertThat(adminFirst.getTotal()).isEqualTo(4); assertThat(adminFirst.getRecords()).hasSize(1);
        assertThat(adminSecond.getRecords()).hasSize(1);
        assertThat(adminSecond.getRecords().getFirst().getTicketId()).isNotEqualTo(adminFirst.getRecords().getFirst().getTicketId());
        query.setCurrent(10);
        assertThat(service.getAdminTicketPage(query).getRecords()).isEmpty();
    }

    /** 账号分页在 SQL 之前拒绝空请求、无效页码、过大页长及超出用户名字段长度的搜索。 */
    @Test void userPageBoundsRejectOverflowAndOversizedFilters() {
        var service = new UserServiceImpl(sessions.getMapper(UserAuthMapper.class), null, null);
        assertThatThrownBy(() -> service.getSupportUserPage(null)).isInstanceOf(BusinessException.class);
        var admin = new AdminUserPageReqDTO(); admin.setCurrent(Long.MAX_VALUE);
        assertThatThrownBy(() -> service.getAdminUserPage(admin)).isInstanceOf(BusinessException.class);
        admin.setCurrent(0);
        assertThatThrownBy(() -> service.getAdminUserPage(admin)).isInstanceOf(BusinessException.class);
        var support = new SupportUserPageReqDTO(); support.setSize(101);
        assertThatThrownBy(() -> service.getSupportUserPage(support)).isInstanceOf(BusinessException.class);
        support.setSize(1); support.setKeyword("名".repeat(51));
        assertThatThrownBy(() -> service.getSupportUserPage(support)).isInstanceOf(BusinessException.class);
    }

    /** 账号仅用于列表读取，密码字段写入不可登录的测试标记，更新时间固定以覆盖排序边界。 */
    private static void seedPagingUser(String username, String role, int status, int deleted) {
        new JdbcTemplate(database).update("INSERT INTO sys_user(user_id,username,password,role,status,is_deleted,update_time) "
                + "VALUES(?,?,'unusable-test-hash',?,?,?,'2026-11-04 00:00:00')", number(), username, role, status, deleted);
    }

    /** 所有验收工单时间和优先级一致，只有主键可稳定区分页码，关键词隔离其他业务测试数据。 */
    private static void seedPagingTicket(String title, long user, int status) {
        String ticket = "T" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        new JdbcTemplate(database).update("INSERT INTO sys_ticket(ticket_id,user_id,title,content,ticket_type,ticket_status,priority,created_at,updated_at) "
                + "VALUES(?,?,?,'分页验收',1,?,1,'2026-11-04 00:00:00','2026-11-04 00:00:00')", ticket, user, title, status);
    }

    private static DriverOrderStore driverStore() { return new DriverOrderStore(database, new DataSourceTransactionManager(database)); }
    private static OrderDelayQueue queue() { return new OrderDelayQueue(database, new DataSourceTransactionManager(database), new RideOrderTimeoutProperties()); }
    private static TicketCreationStore creationStore() { return new TicketCreationStore(database, new DataSourceTransactionManager(database)); }
    private static long number() { return Math.floorMod(UUID.randomUUID().getMostSignificantBits(), Long.MAX_VALUE - 1) + 1; }
    private static void seedOrder(long id) {
        new JdbcTemplate(database).update("INSERT INTO sys_ride_order(order_id,user_id,start_address,start_lat,start_lng,end_address,end_lat,end_lng) VALUES(?,1,'起点',39.9,116.4,'终点',39.8,116.3)", id);
    }
    private static void seedTicket(String id) {
        new JdbcTemplate(database).update("INSERT INTO sys_ticket(ticket_id,user_id,title,content,ticket_type) VALUES(?,1,'费用问题','请核对账单',1)", id);
    }
}
