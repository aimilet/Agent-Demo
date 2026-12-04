/** 管理员原文接口：上传单份 TXT/Markdown，查询构建状态并以附件读取原文件，委托文档服务执行业务。 */
package com.fancy.taxiagent.controller;

import com.fancy.taxiagent.agentbase.rag.RagDocumentService;
import com.fancy.taxiagent.annotation.RequirePermission;
import com.fancy.taxiagent.domain.response.Result;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import java.nio.charset.StandardCharsets;
import java.util.List;

@RestController
@RequestMapping("/rag/documents")
public class RagDocumentController {
    private final RagDocumentService service;
    public RagDocumentController(RagDocumentService service) { this.service = service; }

    /** 文件原文和可靠任务保存后立即返回，客户端按 documentId 查询到 READY 才视为可检索。 */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RequirePermission({"ADMIN"})
    public Result upload(@RequestPart("file") List<MultipartFile> files, @RequestParam(required = false) String title) {
        if (files == null || files.size() != 1) throw new IllegalArgumentException("一次只能上传一个原始文档");
        return Result.ok(service.upload(files.getFirst(), title));
    }

    /** 管理员分页查看原文身份与构建状态，不在列表载入原文件。 */
    @GetMapping
    @RequirePermission({"ADMIN"})
    public Result page(@RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int size) {
        return Result.ok(service.page(page, size));
    }
    /** 上传方通过文档 ID 查询后台构建状态。 */
    @GetMapping("/{documentId}")
    @RequirePermission({"ADMIN"})
    public Result info(@PathVariable String documentId) { return Result.ok(service.get(documentId)); }

    /** 原文以纯文本附件返回，文件名仅用于安全的 Content-Disposition，不用于服务器路径。 */
    @GetMapping("/{documentId}/original")
    @RequirePermission({"ADMIN"})
    public ResponseEntity<byte[]> original(@PathVariable String documentId) {
        var download = service.download(documentId);
        return ResponseEntity.ok().contentType(new MediaType("text", "plain", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(download.document().fileName(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff").cacheControl(CacheControl.noStore()).body(download.data());
    }
}
