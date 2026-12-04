/** 原文分块回归：验证章节、围栏、Unicode 长段与出处行号，语义内容按真实预算保留。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.config.RagProperties;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

class RagDocumentChunkerTest {
    @Test void markdownSectionsKeepHierarchyAndCodeHeadingsAreLiteral() {
        var p = new RagProperties(); var split = new RagDocumentChunker(p, budget());
        String fence = Character.toString(96).repeat(3);
        String text = "# 乘车规则\n\n## 取消\n司机接单后可按规则取消。\n\n" + fence + "\n# 这是代码中的标记\n" + fence + "\n\n## 宠物\n宠物需要装入容器。\n";
        var chunks = split.split(text, true);
        assertThat(chunks).hasSize(2);
        assertThat(chunks.getFirst().section()).isEqualTo("乘车规则 > 取消");
        assertThat(chunks.getFirst().content()).contains("# 这是代码中的标记");
        assertThat(chunks.getFirst().startLine()).isEqualTo(3); assertThat(chunks.getFirst().endLine()).isEqualTo(8);
        assertThat(chunks.getLast().section()).isEqualTo("乘车规则 > 宠物");
        assertThat(chunks.getLast().startLine()).isEqualTo(10); assertThat(chunks.getLast().endLine()).isEqualTo(11);
    }
    @Test void setextTitlesAndPlainTextAreHandledWithoutRenderingMarkdown() {
        var split = new RagDocumentChunker(new RagProperties(), budget());
        var markdown = split.split("取消规则\n=======\n取消费按业务规则收取。\n", true);
        assertThat(markdown).singleElement().satisfies(chunk -> {
            assertThat(chunk.section()).isEqualTo("取消规则"); assertThat(chunk.startLine()).isEqualTo(1); assertThat(chunk.endLine()).isEqualTo(3);
        });
        assertThat(split.split("# 普通文本\n规则正文", false)).singleElement()
                .satisfies(chunk -> { assertThat(chunk.section()).isEmpty(); assertThat(chunk.content()).startsWith("# 普通文本"); });
    }
    /** 长单行仍完整覆盖，分片不切断 emoji，重叠游标推进且每片都能在原文定位。 */
    @Test void longUnicodeParagraphsAreBoundedAndRetainSourceEvidence() {
        var p = new RagProperties(); p.setChunkMaxChars(256); p.setChunkMaxTokens(128); p.setOverlapTokens(24);
        var budget = budget(); var split = new RagDocumentChunker(p, budget);
        String text = "取消费规则🚕。".repeat(200);
        var chunks = split.split(text, false);
        assertThat(chunks).hasSizeGreaterThan(2);
        for (int index = 0; index < chunks.size(); index++) {
            var chunk = chunks.get(index);
            assertThat(chunk.ordinal()).isEqualTo(index); assertThat(chunk.content().length()).isLessThanOrEqualTo(256);
            assertThat(budget.count(chunk.content())).isLessThanOrEqualTo(128); assertThat(text).contains(chunk.content());
            assertThat(chunk.startLine()).isEqualTo(1); assertThat(chunk.endLine()).isEqualTo(1);
            assertThat(Character.isLowSurrogate(chunk.content().charAt(0))).isFalse();
            assertThat(Character.isHighSurrogate(chunk.content().charAt(chunk.content().length() - 1))).isFalse();
        }
        assertThat(chunks.getFirst().content()).startsWith("取消"); assertThat(chunks.getLast().content()).endsWith("🚕。");
    }
    @Test void noBodyAndChunkCountLimitsFailBeforeIndexing() {
        var p = new RagProperties(); var split = new RagDocumentChunker(p, budget());
        assertThatThrownBy(() -> split.split("# 标题\n## 子标题\n", true)).isInstanceOf(IllegalArgumentException.class);
        p.setMaxChunks(1); p.setChunkMaxChars(128); p.setChunkMaxTokens(128);
        assertThatThrownBy(() -> split.split("这是有实际内容的段落。".repeat(100), false)).isInstanceOf(IllegalArgumentException.class);
    }
}
