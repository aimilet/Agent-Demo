/** 管理员文档业务入口：鉴权后可靠保存原文及任务，提供状态和原文件读取，构建由后台执行。 */
package com.fancy.taxiagent.agentbase.rag;

import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.dto.RagDocumentInfo;
import com.fancy.taxiagent.domain.response.PageResult;
import com.fancy.taxiagent.exception.ForbiddenException;
import com.fancy.taxiagent.security.UserTokenContext;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j
public class RagDocumentService {
    private final RagDocumentStore store;
    private final RagProperties properties;
    public record Download(RagDocumentInfo document, byte[] data) {}
    public RagDocumentService(RagDocumentStore store, RagProperties properties) { this.store = store; this.properties = properties; }

    /** 管理员上传只保存原文与任务，不在 HTTP 线程执行分块模型或 ES 批次。 */
    public RagDocumentStore.Accepted upload(MultipartFile file, String title) {
        requireAdmin();
        var accepted = store.enqueue(RagDocumentInput.read(file, title, properties), UserTokenContext.getUserIdInLong());
        log.info("知识库原文已接收: documentId={}, status={}, reused={}", accepted.document().documentId(), accepted.document().status(), accepted.reused());
        return accepted;
    }
    /** 状态和原文管理都复用管理员归属边界，不接受请求体的用户身份。 */
    public RagDocumentInfo get(String id) { requireAdmin(); return store.get(id); }
    public PageResult<RagDocumentInfo> page(int page, int size) { requireAdmin(); return store.page(page, size); }
    public Download download(String id) { requireAdmin(); return new Download(store.get(id), store.original(id)); }

    /** 身份仅来自令牌，业务层也核对角色，不能通过请求体或直接服务调用绕过管理员限制。 */
    private void requireAdmin() {
        UserTokenContext.getRequired();
        if (!UserTokenContext.hasAnyRole("ADMIN")) throw new ForbiddenException("只有管理员可以管理知识库原始文档");
    }
}
