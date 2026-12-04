/** 文档 JDBC 夹具：保留生产存储和真实 Spring 事务生命周期，只替换外部数据库，不代表真实 MySQL 验证。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.config.RagProperties;
import org.springframework.jdbc.core.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import javax.sql.DataSource;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

final class RagDocumentTestDatabase {
    final Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final Manager manager = new Manager();
    final TransactionTemplate transactions = new TransactionTemplate(manager);
    final RagProperties properties;
    final RagDocumentStore store;
    long now;
    long sequence;
    RagDocumentTestDatabase(RagProperties properties) {
        this.properties = properties; store = store(); configure();
    }
    RagDocumentStore store() {
        RagDocumentStore result = new RagDocumentStore(mock(DataSource.class), manager, properties);
        ReflectionTestUtils.setField(result, "jdbc", jdbc); return result;
    }
    /** 模拟时间由测试推进，租约边界仍由生产 SQL 条件决定。 */
    void expire(String id) { synchronized (this) { rows.get(id).put("lease", now - 1); } }
    @SuppressWarnings("unchecked")
    private void configure() {
        when(jdbc.update(anyString(), any(Object[].class))).thenAnswer(call -> update(call.getArgument(0), (Object[]) call.getRawArguments()[1]));
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenAnswer(call ->
                query(call.getArgument(0), call.getArgument(1), (Object[]) call.getRawArguments()[2]));
        when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(call -> query(call.getArgument(0), call.getArgument(1), new Object[0]));
        when(jdbc.queryForList(anyString())).thenAnswer(call -> maps(call.getArgument(0)));
        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenAnswer(call -> (long) rows.size());
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(Object[].class))).thenAnswer(call ->
                owned((Object[]) call.getRawArguments()[2], true) ? 1 : 0);
    }
    private synchronized List<Map<String, Object>> maps(String sql) {
        if (sql.endsWith("LIMIT 0")) return List.of();
        if (!sql.contains("FOR UPDATE SKIP LOCKED")) throw new AssertionError("未覆盖文档查询：" + sql);
        return rows.values().stream().filter(row -> "QUEUED".equals(row.get("status"))
                || "INDEXING".equals(row.get("status")) && ((Number) row.getOrDefault("lease", -1L)).longValue() <= now)
                .sorted(Comparator.comparingLong(row -> ((Number) row.get("id")).longValue()))
                .limit(1).<Map<String, Object>>map(row -> new HashMap<>(row)).toList();
    }
    private synchronized List<?> query(String sql, RowMapper<?> mapper, Object[] args) throws SQLException {
        List<Map<String, Object>> selected;
        if (sql.contains("WHERE upload_key=?")) selected = rows.values().stream().filter(row -> row.get("upload_key").equals(args[0])).toList();
        else if (sql.contains("WHERE document_id=?")) selected = rows.containsKey(args[0]) ? List.of(rows.get(args[0])) : List.of();
        else if (sql.contains("WHERE status='READY'")) selected = rows.values().stream().filter(row -> row.get("status").equals("READY")).limit(65537).toList();
        else if (sql.contains("LIMIT ? OFFSET ?")) selected = rows.values().stream()
                .sorted(Comparator.<Map<String, Object>>comparingLong(row -> ((Number) row.get("id")).longValue()).reversed())
                .skip(((Number) args[1]).longValue()).limit(((Number) args[0]).longValue()).toList();
        else throw new AssertionError("未覆盖文档读取：" + sql);
        List<Object> output = new ArrayList<>();
        for (var row : selected) output.add(mapper.mapRow(resultSet(row), output.size()));
        return output;
    }
    /** 只实现生产存储的固定语句；新增 SQL 不可静默通过。 */
    private synchronized int update(String sql, Object[] a) {
        if (sql.startsWith("INSERT IGNORE")) {
            if (rows.values().stream().anyMatch(row -> row.get("upload_key").equals(a[1]))) return 0;
            Map<String, Object> row = new HashMap<>();
            row.put("id", ++sequence); row.put("document_id", a[0]); row.put("upload_key", a[1]); row.put("file_name", a[2]); row.put("title", a[3]);
            row.put("source_data", ((byte[]) a[4]).clone()); row.put("content_hash", a[5]); row.put("size_bytes", a[6]); row.put("text_chars", a[7]);
            row.put("line_count", a[8]); row.put("uploader_id", a[9]); row.put("status", "QUEUED"); row.put("generation", 0L); row.put("chunk_count", 0);
            row.put("created_at", LocalDateTime.now()); row.put("updated_at", LocalDateTime.now()); rows.put(a[0].toString(), row); return 1;
        }
        if (sql.startsWith("UPDATE sys_rag_document SET status='INDEXING'")) {
            var row = rows.get(a[3]); row.put("status", "INDEXING"); row.put("generation", a[0]); row.put("owner_key", a[1]);
            row.put("lease", now + ((Number) a[2]).longValue() * 1000); row.put("chunk_count", 0); row.put("failure", null); return 1;
        }
        if (sql.startsWith("UPDATE sys_rag_document SET lease_until")) {
            if (!owned(new Object[]{a[1], a[2], a[3]}, true)) return 0;
            rows.get(a[1]).put("lease", now + ((Number) a[0]).longValue() * 1000); return 1;
        }
        if (sql.startsWith("UPDATE sys_rag_document SET status='READY'")) {
            if (!owned(new Object[]{a[1], a[2], a[3]}, true)) return 0;
            var row = rows.get(a[1]); row.put("status", "READY"); row.put("chunk_count", a[0]); row.put("owner_key", null); row.put("lease", -1L); return 1;
        }
        if (sql.startsWith("UPDATE sys_rag_document SET status='FAILED'")) {
            if (!owned(new Object[]{a[1], a[2], a[3]}, false)) return 0;
            var row = rows.get(a[1]); row.put("status", "FAILED"); row.put("failure", a[0]); row.put("owner_key", null); row.put("lease", -1L); return 1;
        }
        if (sql.startsWith("UPDATE sys_rag_document SET status='QUEUED'")) {
            var row = rows.get(a[0]);
            if (row == null) return 0;
            if (a.length == 1 && !row.get("status").equals("FAILED") || a.length > 1 && !owned(a, false)) return 0;
            row.put("status", "QUEUED"); row.put("owner_key", null); row.put("lease", -1L); row.put("chunk_count", 0); row.put("failure", null); return 1;
        }
        throw new AssertionError("未覆盖文档写入：" + sql);
    }
    private synchronized boolean owned(Object[] args, boolean live) {
        Map<String, Object> row = rows.get(args[0]);
        return row != null && "INDEXING".equals(row.get("status")) && Objects.equals(row.get("generation"), args[1])
                && Objects.equals(row.get("owner_key"), args[2]) && (!live || ((Number) row.get("lease")).longValue() > now);
    }
    private ResultSet resultSet(Map<String, Object> row) throws SQLException {
        ResultSet result = mock(ResultSet.class);
        when(result.getString(anyString())).thenAnswer(call -> Objects.toString(row.get(call.getArgument(0)), null));
        when(result.getLong(anyString())).thenAnswer(call -> ((Number) row.get(call.getArgument(0))).longValue());
        when(result.getInt(anyString())).thenAnswer(call -> ((Number) row.get(call.getArgument(0))).intValue());
        when(result.getTimestamp(anyString())).thenAnswer(call -> Timestamp.valueOf((LocalDateTime) row.get(call.getArgument(0))));
        when(result.getBytes(1)).thenReturn(((byte[]) row.get("source_data")).clone());
        return result;
    }
    /** 真实 Spring 回滚与 UNKNOWN 完成状态，跨线程事务有互斥资源快照，避免回滚覆盖另一笔提交。 */
    final class Manager extends AbstractPlatformTransactionManager {
        private final ThreadLocal<Tx> active = new ThreadLocal<>();
        private final ReentrantLock lock = new ReentrantLock();
        boolean unknownNextCommit;
        final class Tx implements SmartTransactionObject {
            Map<String, Map<String, Object>> snapshot;
            boolean rollback;
            @Override public boolean isRollbackOnly() { return rollback; }
            @Override public void flush() { /* 替身直接写入，不需要刷新。 */ }
        }
        @Override protected Object doGetTransaction() { return active.get() == null ? new Tx() : active.get(); }
        @Override protected boolean isExistingTransaction(Object tx) { return active.get() == tx; }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {
            lock.lock(); Tx tx = (Tx) transaction;
            synchronized (RagDocumentTestDatabase.this) {
                tx.snapshot = new LinkedHashMap<>(); rows.forEach((id, row) -> tx.snapshot.put(id, new HashMap<>(row)));
            }
            active.set(tx);
        }
        @Override protected void doCommit(DefaultTransactionStatus status) {
            if (unknownNextCommit) { unknownNextCommit = false; throw new TransactionSystemException("模拟文档提交状态未知"); }
        }
        @Override protected void doRollback(DefaultTransactionStatus status) {
            synchronized (RagDocumentTestDatabase.this) { rows.clear(); rows.putAll(((Tx) status.getTransaction()).snapshot); }
        }
        @Override protected void doSetRollbackOnly(DefaultTransactionStatus status) { ((Tx) status.getTransaction()).rollback = true; }
        @Override protected void doCleanupAfterCompletion(Object transaction) { active.remove(); lock.unlock(); }
    }
}
