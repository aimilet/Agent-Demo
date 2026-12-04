/** 规则答复证据：按单次请求记录 RAG 命中，只从服务端原文与出处生成答复，防止模型补造平台政策。 */
package com.fancy.taxiagent.agentbase.rag;

import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import java.util.*;

public final class RuleAnswerEvidence {
    public static final String PROMPT = """
            当前任务是 RULES。先调用 searchKnowledgeBase 检索本轮规则；历史助手答复不是依据。
            工具调用阶段不向用户宣告任何政策结论。完成检索后，只输出 JSON：{"sourceIds":["引用 ID"]}。
            sourceIds 只能选择本次检索中直接回答当前规则或操作流程问题的引用 ID，最多五条，不填写解释或其他字段。
            未找到直接回答当前问题的条款或指引时，输出 {"sourceIds":[]}。
            例如询问取消政策时，客服入口说明不是取消规则；用户询问如何联系客服时，客服入口指引就是有效依据，应选择它的引用 ID。
            不用通用经验补充能否取消、免费时限或费用；服务端会展示所选资料的完整原文和真实出处。
            """;
    private record Evidence(String content, String source) {}
    private final ObjectMapper json;
    private final Map<String, Evidence> evidence = new LinkedHashMap<>();
    private boolean searched;
    private boolean selectedSources;

    /** 每个规则请求独立持有证据，严格解析模型选择，不能跨用户或跨请求复用来源。 */
    public RuleAnswerEvidence(ObjectMapper json) {
        this.json = json.copy().deactivateDefaultTyping().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    /** 只记录本轮真实检索的结构化命中；空结果与故障不产生可引用条款。 */
    public void record(String data) {
        searched = true;
        if (data == null || !data.startsWith("{")) return;
        JsonNode hits = read(data).path("hits");
        if (!hits.isArray() || hits.size() > 10) throw new MailboxException("本次规则检索证据格式无效。");
        for (JsonNode hit : hits) {
            String id = field(hit, "id"), content = field(hit, "content"), kind = field(hit, "kind");
            if (id.isBlank() || id.length() > 128 || content.isBlank()) throw new MailboxException("本次规则检索证据不完整。");
            JsonNode source = hit.path("source");
            String label;
            if ("DOCUMENT".equals(kind)) {
                if (!source.path("startLine").canConvertToInt() || !source.path("endLine").canConvertToInt()
                        || source.path("startLine").intValue() < 1 || source.path("endLine").intValue() < source.path("startLine").intValue())
                    throw new MailboxException("本次规则文档出处不完整。");
                label = field(source, "fileName") + "；" + field(source, "section")
                        + "；行 " + source.path("startLine").intValue() + "-" + source.path("endLine").intValue();
            } else if ("QA".equals(kind)) {
                label = "FAQ：" + field(source, "question") + "（组 " + field(source, "groupId") + "）";
            } else throw new MailboxException("本次规则检索来源类型无效。");
            evidence.put(id, new Evidence(content, label));
        }
    }

    /** 模型只能选择来源，不能提供政策正文；完整引用保留原文的条件、时限及否定语义。 */
    public String answer(String selection) {
        if (!searched) throw new MailboxException("本次尚未完成规则检索，暂不能提供规则答复。");
        if (selection == null || selection.length() > 4096) throw new MailboxException("本次规则答复缺少有效出处。");
        JsonNode root = read(selection), ids = root.path("sourceIds");
        if (!root.isObject() || root.size() != 1 || !ids.isArray() || ids.size() > 5)
            throw new MailboxException("本次规则答复未按可核验出处生成，请重新查询。");
        if (ids.isEmpty()) return "本次没有检索到能直接回答该问题的正式条款，暂时不能确认相关规则。"
                + "你可以在“我的工单”中联系人工客服；核验具体订单的取消条件时，请提供订单号。";
        Set<String> selected = new LinkedHashSet<>();
        List<String> quotes = new ArrayList<>();
        for (JsonNode id : ids) {
            if (!id.isTextual() || !selected.add(id.textValue()) || !evidence.containsKey(id.textValue()))
                throw new MailboxException("本次规则答复引用了未经检索核验的出处。");
            Evidence item = evidence.get(id.textValue());
            quotes.add(item.content() + "\n来源：" + item.source());
        }
        selectedSources = true;
        return "检索到的资料原文：\n\n" + String.join("\n\n", quotes);
    }

    /** 引用选择为空时，不把无关检索命中当成可驱动依赖写入的规则事实。 */
    public boolean hasSelectedSources() { return selectedSources; }

    private JsonNode read(String value) {
        try {
            JsonNode node = json.readTree(value);
            if (node == null) throw new MailboxException("本次规则答复缺少可核验的结构化依据。");
            return node;
        } catch (JsonProcessingException invalid) { throw new MailboxException("本次规则答复缺少可核验的结构化依据。"); }
    }

    private String field(JsonNode node, String name) {
        if (!node.path(name).isTextual()) throw new MailboxException("本次规则检索证据字段无效。");
        return node.path(name).textValue();
    }
}
