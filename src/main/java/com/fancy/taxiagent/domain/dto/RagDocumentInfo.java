/** 管理员文档视图：返回原文身份与构建状态，原文件和租约信息由文档服务单独读取。 */
package com.fancy.taxiagent.domain.dto;

import java.time.LocalDateTime;

public record RagDocumentInfo(String documentId, String fileName, String title, long sizeBytes,
        int textChars, int lineCount, int chunkCount, Status status, String failure,
        LocalDateTime createdAt, LocalDateTime updatedAt) {
    public enum Status { QUEUED, INDEXING, READY, FAILED }
}
