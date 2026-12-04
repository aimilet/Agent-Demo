/** 可选真实 MyBatis/MySQL 回归：在随机隔离库验证历史消息、偏好待办的实际 SQL 与共同事务。 */
package com.fancy.taxiagent.contextmemory;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.config.ChatMemoryProperties;
import com.fancy.taxiagent.domain.entity.Chat;
import com.fancy.taxiagent.mapper.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.messages.*;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "TAXIAGENT_MAILBOX_TEST_MYSQL_URL", matches = "jdbc:mysql:.*")
class ContextMemoryMysqlTest {
    private static final String schema = "taxi_memory_test_" + UUID.randomUUID().toString().replace("-", "");
    private static DriverManagerDataSource server;
    private static DataSource database;
    private static JdbcTemplate jdbc;
    private static SqlSessionTemplate sessions;
    private static TransactionTemplate transactions;
    private static MysqlMemory memory;
    private static PreferenceStore preferences;
    private static boolean created;

    /** 沿用既有测试授权，只创建随机库；所有 Mapper 使用与生产一致的 MyBatis-Plus 和 Spring 事务。 */
    @BeforeAll
    static void prepareDatabase() throws Exception {
        Assumptions.assumeTrue("YES".equals(System.getenv("TAXIAGENT_MAILBOX_TEST_ALLOW_DDL")));
        String url = System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_URL");
        if (url.length() > 2048 || url.contains("@") || url.matches("(?i).*[?&](user|password)=.*"))
            throw new IllegalArgumentException("测试 URL 不能内嵌账号口令");
        server = new DriverManagerDataSource(url,
                Objects.requireNonNull(System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_USER")),
                Objects.requireNonNullElse(System.getenv("TAXIAGENT_MAILBOX_TEST_MYSQL_PASSWORD"), ""));
        new JdbcTemplate(server).execute("CREATE DATABASE `" + schema + "` CHARACTER SET utf8mb4");
        created = true;
        database = new AbstractDataSource() {
            @Override public Connection getConnection() throws SQLException {
                Connection connection = server.getConnection(); connection.setCatalog(schema); return connection;
            }
            @Override public Connection getConnection(String user, String password) throws SQLException {
                Connection connection = server.getConnection(user, password); connection.setCatalog(schema); return connection;
            }
        };
        jdbc = new JdbcTemplate(database);
        String init = Files.readString(Path.of("src/main/resources/sql/init.sql"));
        for (String table : List.of("sys_chat", "sys_messages", "sys_chat_context_snapshot",
                "sys_chat_memory_cursor", "sys_user_preference")) {
            var definition = Pattern.compile("(?is)CREATE\\s+TABLE\\s+`?" + Pattern.quote(table) + "`?\\s*\\(").matcher(init);
            if (!definition.find()) throw new IllegalStateException("测试缺少表定义：" + table);
            jdbc.execute(init.substring(definition.start(), init.indexOf(';', definition.start()) + 1));
        }
        var configuration = new MybatisConfiguration();
        configuration.setMapUnderscoreToCamelCase(true);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(database);
        factory.setConfiguration(configuration);
        var sqlSessions = Objects.requireNonNull(factory.getObject());
        for (Class<?> mapper : List.of(ChatMapper.class, ChatMessageMapper.class, ChatContextSnapshotMapper.class,
                ChatMemoryCursorMapper.class, UserPreferenceMapper.class, TaskContextSnapshotMapper.class))
            configuration.addMapper(mapper);
        sessions = new SqlSessionTemplate(sqlSessions);
        transactions = new TransactionTemplate(new DataSourceTransactionManager(database));
        preferences = new PreferenceStore(sessions.getMapper(UserPreferenceMapper.class),
                sessions.getMapper(ChatMemoryCursorMapper.class), new ChatMemoryProperties());
        var snapshots = new ContextSnapshotStore(sessions.getMapper(ChatContextSnapshotMapper.class),
                sessions.getMapper(TaskContextSnapshotMapper.class));
        memory = new MysqlMemory(sessions.getMapper(ChatMessageMapper.class), new MessageParser(),
                snapshots, new StaticApplicationContext(), preferences);
    }

    /** 清理仅使用本次生成且实际创建成功的随机库名。 */
    @AfterAll
    static void dropDatabase() {
        if (created) new JdbcTemplate(server).execute("DROP DATABASE `" + schema + "`");
    }

    /** 首次检查点真实插入两条消息和待办，提交后的冷读保留同一来源 ID。 */
    @Test
    void historyAndPendingCursorCommitWithAuthoritativeMessageIds() {
        String chat = seedChat("1");
        var saved = append("1", chat, List.of(new UserMessage("成都天气如何？"), new AssistantMessage("正在查询天气")));
        assertThat(saved).hasSize(2);
        assertThat(HistorySource.id(saved.getFirst())).isPositive();
        assertThat(HistorySource.id(saved.getLast())).isGreaterThan(HistorySource.id(saved.getFirst()));
        var cursor = preferences.cursor("1", chat);
        assertThat(cursor.getPendingMessageId()).isEqualTo(HistorySource.id(saved.getLast()));
        assertThat(cursor.getProcessedMessageId()).isZero();
        assertThat(memory.getAll(chat)).extracting(HistorySource::id)
                .containsExactly(HistorySource.id(saved.getFirst()), HistorySource.id(saved.getLast()));
        assertThat(memory.getAll(chat)).extracting(Message::getText).containsExactly("成都天气如何？", "正在查询天气");
    }

    /** 已初始化游标走真实重复键分支，新检查点推进待办，旧消息重报不能回退进度。 */
    @Test
    void existingCursorAdvancesMonotonicallyAcrossCheckpoints() {
        String chat = seedChat("1");
        assertThat(preferences.cursor("1", chat).getPendingMessageId()).isZero();
        var first = append("1", chat, List.of(new UserMessage("以后默认快车")));
        var second = append("1", chat, List.of(new AssistantMessage("已记录偏好")));
        preferences.markPending(new HistoryPersisted("1", chat, HistorySource.id(first.getLast())));
        var cursor = preferences.cursor("1", chat);
        assertThat(cursor.getPendingMessageId()).isEqualTo(HistorySource.id(second.getLast()));
        assertThat(cursor.getUserId()).isEqualTo("1");
        assertThat(cursor.getRevision()).isZero();
    }

    /** 进度 SQL 必须同时匹配会话所有者和消息归属，不能接受其他用户或其他会话的来源。 */
    @Test
    void pendingWriteRejectsForeignOwnerAndMessageSource() {
        String chat = seedChat("1"), other = seedChat("2");
        var saved = append("2", other, List.of(new UserMessage("其他用户的历史")));
        var mapper = sessions.getMapper(ChatMemoryCursorMapper.class);
        assertThat(mapper.markPending("2", chat, HistorySource.id(saved.getLast()))).isZero();
        assertThat(mapper.markPending("1", chat, HistorySource.id(saved.getLast()))).isZero();
        assertThat(mapper.selectById(chat)).isNull();
        assertThatThrownBy(() -> append("2", chat, List.of(new UserMessage("越权写入"))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(memory.getAll(chat)).isEmpty();
    }

    /** 外层事务回滚时消息、快照和待办一起消失，重新保存不会遗留或重复原批次。 */
    @Test
    void rollbackRemovesHistorySnapshotAndPendingWorkTogether() {
        String chat = seedChat("1");
        assertThatThrownBy(() -> transactions.execute(status -> {
            memory.append("1", chat, List.of(new UserMessage("请查询天气")));
            throw new IllegalStateException("模拟检查点回滚");
        })).isInstanceOf(IllegalStateException.class).hasMessage("模拟检查点回滚");
        assertThat(memory.getAll(chat)).isEmpty();
        assertThat(sessions.getMapper(ChatMemoryCursorMapper.class).selectById(chat)).isNull();
        assertThat(sessions.getMapper(ChatContextSnapshotMapper.class).selectById(chat)).isNull();
        assertThat(append("1", chat, List.of(new UserMessage("请查询天气")))).hasSize(1);
        assertThat(memory.getAll(chat)).hasSize(1);
    }

    /** 每项测试使用独立会话，既验证真实会话 Mapper，也避免测试顺序互相影响。 */
    private static String seedChat(String userId) {
        String chatId = UUID.randomUUID().toString();
        sessions.getMapper(ChatMapper.class).insert(Chat.builder().chatId(chatId)
                .userId(Long.valueOf(userId)).title("真实历史事务验收").build());
        return chatId;
    }

    /** 与邮箱检查点一致，将历史追加和偏好待办放在同一 Spring 数据库事务中。 */
    private static List<Message> append(String userId, String chatId, List<Message> messages) {
        return transactions.execute(status -> memory.append(userId, chatId, messages));
    }
}
