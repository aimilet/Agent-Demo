/** 可选真实 MySQL 回归：只在显式授权的随机隔离库中验证原文上传幂等、行锁领取和代次发布事务。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.dto.RagDocumentInfo;
import com.fancy.taxiagent.exception.BusinessException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

@EnabledIfEnvironmentVariable(named = "TAXIAGENT_MAILBOX_TEST_MYSQL_URL", matches = "jdbc:mysql:.*")
class RagDocumentMysqlTest {
    private static final String schema = "taxi_rag_test_" + UUID.randomUUID().toString().replace("-", "");
    private static DriverManagerDataSource server;
    private static DataSource database;
    private static boolean created;

    /** 使用既有显式 DDL 授权，迁移只作用于随机测试库，绝不使用 URL 指向的业务库。 */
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
        String migration = Files.readString(Path.of("src/main/resources/sql/migrations/V20261103_05_document_rag.sql"));
        JdbcTemplate jdbc = new JdbcTemplate(database);
        for (String statement : migration.split(";")) if (!statement.isBlank()) jdbc.execute(statement);
    }

    /** 仅清理本次随机生成的测试库，是否创建由 prepareDatabase 的授权与结果共同决定。 */
    @AfterAll
    static void dropDatabase() {
        if (created) new JdbcTemplate(server).execute("DROP DATABASE `" + schema + "`");
    }

    /** 两个独立存储实例同时上传和领取，真实唯一键与 SKIP LOCKED 只生成一份原文和一个 owner。 */
    @Test void concurrentUploadsAndClaimsShareOneDatabaseIdentity() throws Exception {
        var properties = new RagProperties();
        var first = store(properties); var second = store(properties);
        var input = upload("并发规则.txt", "并发原文 " + UUID.randomUUID(), properties);
        var workers = Executors.newFixedThreadPool(2);
        CountDownLatch uploads = new CountDownLatch(1), claims = new CountDownLatch(1);
        try {
            var a = workers.submit(() -> { uploads.await(); return first.enqueue(input, 1); });
            var b = workers.submit(() -> { uploads.await(); return second.enqueue(input, 2); });
            uploads.countDown();
            var saved = a.get(10, TimeUnit.SECONDS); var retry = b.get(10, TimeUnit.SECONDS);
            assertThat(retry.document().documentId()).isEqualTo(saved.document().documentId());
            assertThat(first.original(saved.document().documentId())).containsExactly(input.original());
            assertThat(new JdbcTemplate(database).queryForObject("SELECT COUNT(*) FROM sys_rag_document WHERE upload_key=?", Integer.class, input.uploadKey())).isEqualTo(1);
            var old = workers.submit(() -> { claims.await(); return first.claim(); });
            var other = workers.submit(() -> { claims.await(); return second.claim(); });
            claims.countDown();
            List<Optional<RagDocumentStore.Claim>> accepted = List.of(old.get(10, TimeUnit.SECONDS), other.get(10, TimeUnit.SECONDS));
            assertThat(accepted.stream().filter(Optional::isPresent).count()).isEqualTo(1);
            first.ready(accepted.stream().flatMap(Optional::stream).findFirst().orElseThrow(), 1);
        } finally { workers.shutdownNow(); }
    }

    /** 数据库租约过期后新代次才能发布，旧 owner 的续租、失败和重新排队都不能覆盖新状态。 */
    @Test void expiredOwnerCannotPublishOrChangeNewGeneration() {
        var properties = new RagProperties();
        var first = store(properties); var second = store(properties);
        String id = first.enqueue(upload("租约规则.txt", "租约原文 " + UUID.randomUUID(), properties), 1).document().documentId();
        var old = first.claim().orElseThrow();
        new JdbcTemplate(database).update("UPDATE sys_rag_document SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE document_id=?", id);
        var current = second.claim().orElseThrow();
        assertThat(current.generation()).isGreaterThan(old.generation());
        assertThat(first.heartbeat(old)).isFalse();
        assertThatThrownBy(() -> first.requireLive(old)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> first.ready(old, 1)).isInstanceOf(BusinessException.class);
        first.failed(old, "旧代次失败"); first.requeue(old);
        assertThat(first.get(id).status()).isEqualTo(RagDocumentInfo.Status.INDEXING);
        second.ready(current, 1);
        assertThat(first.active()).containsKey(current.publicationKey()).doesNotContainKey(old.publicationKey());
    }

    /** 原文保存和任务状态加入同一真实事务；外层回滚后不会留下文件、上传身份或 INDEXING 任务。 */
    @Test void rollbackRemovesOriginalAndQueuedWorkTogether() {
        var properties = new RagProperties(); var documents = store(properties);
        var input = upload("事务规则.txt", "事务原文 " + UUID.randomUUID(), properties);
        var transactions = new TransactionTemplate(new DataSourceTransactionManager(database));
        assertThatThrownBy(() -> transactions.execute(status -> {
            documents.enqueue(input, 1); documents.claim(); throw new IllegalStateException("模拟事务回滚");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(new JdbcTemplate(database).queryForObject("SELECT COUNT(*) FROM sys_rag_document WHERE upload_key=?", Integer.class, input.uploadKey())).isZero();
        var accepted = documents.enqueue(input, 1);
        assertThat(accepted.reused()).isFalse();
        documents.ready(documents.claim().orElseThrow(), 1);
    }

    private static RagDocumentStore store(RagProperties properties) {
        var store = new RagDocumentStore(database, new DataSourceTransactionManager(database), properties);
        store.afterPropertiesSet(); return store;
    }
}
