/** 权威文档存储：原文件、上传去重和构建租约保存在 MySQL，READY 代次是检索可见性的唯一来源。 */
package com.fancy.taxiagent.agentbase.rag;

import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.dto.RagDocumentInfo;
import com.fancy.taxiagent.domain.response.PageResult;
import com.fancy.taxiagent.exception.BusinessException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

@Service
public class RagDocumentStore implements InitializingBean {
    private static final String COLUMNS = "document_id,file_name,title,size_bytes,text_chars,line_count,chunk_count,status,failure,created_at,updated_at";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final RagProperties properties;
    public record Accepted(RagDocumentInfo document, boolean reused) {}
    public record Claim(String documentId, long generation, String owner, String sourceHash, RagDocumentInfo document) {
        public String publicationKey() { return documentId + ":" + generation; }
    }
    public record Active(RagDocumentInfo document, long generation, String sourceHash) {
        public String publicationKey() { return document.documentId() + ":" + generation; }
    }

    public RagDocumentStore(DataSource source, PlatformTransactionManager manager, RagProperties properties) {
        jdbc = new JdbcTemplate(source); transactions = new TransactionTemplate(manager); this.properties = properties;
    }
    /** 启动时确认迁移已经执行，缺表或缺字段不能静默丢弃管理员上传待办。 */
    @Override public void afterPropertiesSet() {
        jdbc.queryForList("SELECT " + COLUMNS + ",upload_key,source_data,content_hash,generation,owner_key,lease_until FROM sys_rag_document LIMIT 0");
    }

    /** 原文与可靠任务同事务创建；失败任务由管理员重新提交同一文件明确重试。 */
    public Accepted enqueue(RagDocumentInput.Upload upload, long uploader) {
        if (uploader <= 0) throw new IllegalArgumentException("上传用户身份非法");
        return transactions.execute(status -> {
            String id = UUID.randomUUID().toString();
            int inserted = jdbc.update("INSERT IGNORE INTO sys_rag_document(document_id,upload_key,file_name,title,source_data,content_hash,size_bytes,text_chars,line_count,uploader_id,status) "
                    + "VALUES(?,?,?,?,?,?,?,?,?,?,'QUEUED')", id, upload.uploadKey(), upload.fileName(), upload.title(), upload.original(),
                    upload.contentHash(), upload.original().length, upload.textChars(), upload.lineCount(), uploader);
            List<RagDocumentInfo> records = jdbc.query("SELECT " + COLUMNS + " FROM sys_rag_document WHERE upload_key=? FOR UPDATE", this::info, upload.uploadKey());
            if (records.size() != 1) throw new IllegalStateException("文档上传身份缺失或不唯一");
            RagDocumentInfo saved = records.getFirst();
            if (saved.status() == RagDocumentInfo.Status.FAILED)
                jdbc.update("UPDATE sys_rag_document SET status='QUEUED',failure=NULL,owner_key=NULL,lease_until=NULL,chunk_count=0 WHERE document_id=? AND status='FAILED'", saved.documentId());
            return new Accepted(get(saved.documentId()), inserted == 0);
        });
    }

    /** 管理视图只读取元数据，不把原文件或后台执行凭据放进列表与状态响应。 */
    public RagDocumentInfo get(String documentId) {
        identity(documentId);
        return jdbc.query("SELECT " + COLUMNS + " FROM sys_rag_document WHERE document_id=?", this::info, documentId).stream()
                .findFirst().orElseThrow(() -> new BusinessException(404, "文档不存在"));
    }
    /** 对分页范围设上限，所有查询参数都使用 JDBC 绑定。 */
    public PageResult<RagDocumentInfo> page(int page, int size) {
        if (page < 1 || page > 1_000_000 || size < 1 || size > 100) throw new IllegalArgumentException("文档分页参数非法");
        long count = Objects.requireNonNull(jdbc.queryForObject("SELECT COUNT(*) FROM sys_rag_document", Long.class));
        List<RagDocumentInfo> values = jdbc.query("SELECT " + COLUMNS + " FROM sys_rag_document ORDER BY id DESC LIMIT ? OFFSET ?", this::info, size, (page - 1) * size);
        return PageResult.<RagDocumentInfo>builder().page(page).size(size).total(count).records(values).build();
    }

    /** 读取原文件只使用服务器文档 ID，不将上传名称解释成磁盘路径。 */
    public byte[] original(String documentId) {
        identity(documentId);
        List<byte[]> data = jdbc.query("SELECT source_data FROM sys_rag_document WHERE document_id=?", (result, row) -> result.getBytes(1), documentId);
        if (data.size() != 1) throw new BusinessException(404, "文档不存在");
        return data.getFirst();
    }

    /** 每次接管递增代次，旧实例的 ES 写入留在旧命名空间，不能成为新发布内容。 */
    public Optional<Claim> claim() {
        return transactions.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT document_id,generation,content_hash FROM sys_rag_document "
                    + "WHERE status='QUEUED' OR (status='INDEXING' AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(6))) "
                    + "ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED");
            if (rows.isEmpty()) return Optional.empty();
            Map<String, Object> row = rows.getFirst(); String id = row.get("document_id").toString();
            long generation = Math.addExact(((Number) row.get("generation")).longValue(), 1);
            String owner = UUID.randomUUID().toString();
            jdbc.update("UPDATE sys_rag_document SET status='INDEXING',generation=?,owner_key=?,lease_until=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),failure=NULL,chunk_count=0 WHERE document_id=?",
                    generation, owner, properties.getLeaseSeconds(), id);
            return Optional.of(new Claim(id, generation, owner, row.get("content_hash").toString(), get(id)));
        });
    }

    /** 只有当前代次的有效租约可以续期，过期 owner 不能重新获得执行权。 */
    public boolean heartbeat(Claim claim) {
        return jdbc.update("UPDATE sys_rag_document SET lease_until=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)) WHERE document_id=? AND generation=? AND owner_key=? "
                + "AND status='INDEXING' AND lease_until>CURRENT_TIMESTAMP(6)", properties.getLeaseSeconds(), claim.documentId(), claim.generation(), claim.owner()) == 1;
    }
    /** 派发外部操作前核对租约；失权直接停止，由新代次完成后续构建。 */
    public void requireLive(Claim claim) {
        Integer owned = jdbc.queryForObject("SELECT COUNT(*) FROM sys_rag_document WHERE document_id=? AND generation=? AND owner_key=? AND status='INDEXING' AND lease_until>CURRENT_TIMESTAMP(6)",
                Integer.class, claim.documentId(), claim.generation(), claim.owner());
        if (owned == null || owned != 1) throw new BusinessException(409, "文档构建执行权已失效");
    }
    /** ES 批次全部成功并刷新后才发布当前代次，部分批次永远不参与检索。 */
    public void ready(Claim claim, int chunks) {
        if (chunks < 1 || chunks > properties.getMaxChunks()) throw new IllegalArgumentException("文档片段数量非法");
        if (jdbc.update("UPDATE sys_rag_document SET status='READY',chunk_count=?,failure=NULL,owner_key=NULL,lease_until=NULL WHERE document_id=? AND generation=? AND owner_key=? "
                + "AND status='INDEXING' AND lease_until>CURRENT_TIMESTAMP(6)", chunks, claim.documentId(), claim.generation(), claim.owner()) != 1)
            throw new BusinessException(409, "文档发布执行权已失效");
    }
    /** 只结束自己的工作，迟到实例不能把新构建或 READY 文档改为失败。 */
    public void failed(Claim claim, String reason) {
        if (reason == null || reason.length() > 256) throw new IllegalArgumentException("文档失败说明非法");
        jdbc.update("UPDATE sys_rag_document SET status='FAILED',failure=?,owner_key=NULL,lease_until=NULL WHERE document_id=? AND generation=? AND owner_key=? AND status='INDEXING'",
                reason, claim.documentId(), claim.generation(), claim.owner());
    }
    /** 尚未派发的工作入队失败时恢复 QUEUED，代次保留，下一次领取使用新身份。 */
    public void requeue(Claim claim) {
        jdbc.update("UPDATE sys_rag_document SET status='QUEUED',owner_key=NULL,lease_until=NULL WHERE document_id=? AND generation=? AND owner_key=? AND status='INDEXING'",
                claim.documentId(), claim.generation(), claim.owner());
    }

    /** READY 代次在召回前进入 ES terms 过滤，未完成/失效片段不能挤占检索候选窗口。 */
    public Map<String, Active> active() {
        List<Active> values = jdbc.query("SELECT " + COLUMNS + ",generation,content_hash FROM sys_rag_document WHERE status='READY' ORDER BY id LIMIT 65537",
                (result, row) -> new Active(info(result, row), result.getLong("generation"), result.getString("content_hash")));
        if (values.size() > 65536) throw new BusinessException(503, "可检索文档超过当前索引筛选上限");
        Map<String, Active> active = new LinkedHashMap<>(); values.forEach(value -> active.put(value.publicationKey(), value)); return Map.copyOf(active);
    }
    private RagDocumentInfo info(ResultSet result, int row) throws SQLException {
        return new RagDocumentInfo(result.getString("document_id"), result.getString("file_name"), result.getString("title"),
                result.getLong("size_bytes"), result.getInt("text_chars"), result.getInt("line_count"), result.getInt("chunk_count"),
                RagDocumentInfo.Status.valueOf(result.getString("status")), result.getString("failure"),
                result.getTimestamp("created_at").toLocalDateTime(), result.getTimestamp("updated_at").toLocalDateTime());
    }
    private void identity(String id) {
        if (id == null || !id.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"))
            throw new IllegalArgumentException("文档 ID 格式非法");
    }
}
