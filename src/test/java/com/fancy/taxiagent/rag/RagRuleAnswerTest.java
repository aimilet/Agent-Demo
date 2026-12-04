/** 规则证据回归：无依据、伪造来源和模型补写政策均不能展示；有效来源保留完整条件与出处。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fancy.taxiagent.agentbase.rag.RuleAnswerEvidence;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class RagRuleAnswerTest {
    /** 即使模型把无依据声明与“未找到条款”放在同一回复中，也不能作为规则正文输出。 */
    @Test void emptyLookupCannotDisplayInventedCancellationPolicy() {
        var evidence = new RuleAnswerEvidence(new ObjectMapper());
        evidence.record("未找到相关知识库条目。");
        assertThat(evidence.answer("{\"sourceIds\":[]}")).contains("不能确认相关规则").doesNotContain("可以免费取消");
        for (String reply : List.of("没有找到条款，但司机接单后可以免费取消。",
                "{\"sourceIds\":[],\"answer\":\"仍然可以取消\"}"))
            assertThatThrownBy(() -> evidence.answer(reply)).isInstanceOf(MailboxException.class);
    }

    /** 原文完整展示，不能抽掉“不”、等待时限或其他条件后改变政策含义。 */
    @Test void selectedSourceKeepsCompleteTextAndServerProvidedCitation() throws Exception {
        String text = "测试条款：开始行程后不可直接取消；此前须先核验费用。";
        var evidence = evidence(text);
        assertThat(evidence.answer("{\"sourceIds\":[\"rule_1\"]}"))
                .contains(text, "乘车规则.md", "行 3-5");
        assertThatThrownBy(() -> evidence.answer("{\"sourceIds\":[\"rule_1\"],\"quote\":\"可以取消\"}"))
                .isInstanceOf(MailboxException.class);
    }

    /** 引用必须来自本轮查询；未知 ID、重复来源、错误类型和跨请求来源都被拒绝。 */
    @Test void invalidOrUnqueriedSourcesCannotBecomePolicyEvidence() throws Exception {
        var evidence = evidence("本地测试条款。");
        for (String reply : List.of("{\"sourceIds\":[\"other\"]}", "{\"sourceIds\":[\"rule_1\",\"rule_1\"]}",
                "{\"sourceIds\":[1]}", "{\"sourceIds\":{}}", "{\"sourceIds\":[]}{}"))
            assertThatThrownBy(() -> evidence.answer(reply)).isInstanceOf(MailboxException.class);
        var next = new RuleAnswerEvidence(new ObjectMapper());
        assertThatThrownBy(() -> next.answer("{\"sourceIds\":[\"rule_1\"]}")).isInstanceOf(MailboxException.class);
    }

    private RuleAnswerEvidence evidence(String text) throws Exception {
        var json = new ObjectMapper();
        var evidence = new RuleAnswerEvidence(json);
        evidence.record(json.writeValueAsString(Map.of("hits", List.of(Map.of("kind", "DOCUMENT", "id", "rule_1", "content", text,
                "source", Map.of("fileName", "乘车规则.md", "section", "取消", "startLine", 3, "endLine", 5))))));
        return evidence;
    }
}
