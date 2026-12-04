/** ES 原文片段：索引代次隔离失效工作，正文向量与章节信息用于检索，原文身份来自 MySQL。 */
package com.fancy.taxiagent.domain.entity;

import lombok.Data;
import java.util.List;

@Data
public class RagDocumentChunk {
    private String id;
    private String documentId;
    private long generation;
    private String publicationKey;
    private String sourceHash;
    private int ordinal;
    private String title;
    private String section;
    private int startLine;
    private int endLine;
    private String content;
    private List<Float> contentVector;
}
