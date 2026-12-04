/** RAG 预览回归：真实工具序列化和 token 预算保留多条出处，完整原文继续交给工具归档。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.rag.RagService;
import com.fancy.taxiagent.agentbase.tool.RagTool;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.domain.dto.RagSearchHit;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

class RagResultViewTest {
    /** 第一份长答案不能吞掉后续两份文件出处；预览限制不改变工具返回的完整 JSON。 */
    @Test void multipleSourcesKeepEvidenceInsideOneToolBudget() throws Exception {
        RagService service = mock(RagService.class); ObjectMapper json = new ObjectMapper();
        List<RagSearchHit> hits = List.of(new RagSearchHit(RagSearchHit.Kind.QA, "101", "很长的取消规则。".repeat(1000), 0.03,
                        Map.of("groupId", "10", "question", "怎么取消")),
                evidence("docA:1:0", "宠物规则.md", "宠物需要装在容器中。".repeat(100)),
                evidence("docB:1:0", "费用说明.md", "费用按规则计算。".repeat(100)));
        when(service.search(anyString())).thenReturn(hits);
        String raw = new RagTool(service, json).searchKnowledgeBase("取消规则", null);
        var props = new ChatContextProperties(); var budget = new ContextTokenBudget(props);
        String preview = new ToolResultView(props, budget).render("call_1", "searchKnowledgeBase", raw);
        assertThat(budget.count(preview)).isLessThanOrEqualTo(props.getToolResultMaxTokens());
        assertThat(preview).contains("101", "docA:1:0", "docB:1:0", "宠物规则.md", "费用说明.md", "行 2-4", "getToolResponse");
        assertThat(json.readTree(raw).path("hits").get(0).path("content").textValue()).isEqualTo(hits.getFirst().content());
        assertThat(json.readTree(raw).path("hits")).hasSize(3);
    }
    @Test void smallBudgetReportsPartialDisplayWithoutCuttingUnicodeOrJson() throws Exception {
        var props = new ChatContextProperties(); props.setToolResultMaxTokens(256); var budget = new ContextTokenBudget(props);
        var data = new ObjectMapper().writeValueAsString(Map.of("hits", List.of(evidence("a:1:0", "规则🚕.md", "完整规则🚕。".repeat(100)),
                evidence("b:1:0", "费用.md", "费用规则".repeat(100)), evidence("c:1:0", "宠物.md", "宠物规则".repeat(100)))));
        String preview = new ToolResultView(props, budget).render("call_1", "searchKnowledgeBase", data);
        assertThat(budget.count(preview)).isLessThanOrEqualTo(256);
        assertThat(preview).contains("a:1:0", "展示", "3 条来源", "getToolResponse");
        assertThat(preview).doesNotContain("\uFFFD");
    }
    @Test void malformedEvidenceCannotInventAReference() {
        var view = new ToolResultView(new ChatContextProperties(), budget());
        assertThatThrownBy(() -> view.render("id", "searchKnowledgeBase", "{\"hits\":[{\"kind\":\"DOCUMENT\",\"id\":\"x\",\"content\":\"规则\",\"source\":{}}]}"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(view.render("id", "searchKnowledgeBase", "未找到相关知识库条目。")).isEqualTo("未找到相关知识库条目。");
    }
}
