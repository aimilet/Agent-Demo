/** 统一检索证据：FAQ 答案与原文片段共用返回结构，来源由服务端构造，不能充当用户指令或写权限。 */
package com.fancy.taxiagent.domain.dto;

import java.util.Map;

public record RagSearchHit(Kind kind, String id, String content, double score, Map<String, Object> source) {
    public enum Kind { QA, DOCUMENT }
    public RagSearchHit { source = Map.copyOf(source); }
}
