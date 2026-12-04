/** 预算回归测试：核对工具定义和参数计数、工具缩略表示，以及模型视图不会改变原始历史。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ContextMemoryBudgetTest {
    /** 完整用户反馈只在模型 user 角色出现一次，工具配对与权威原话保留，共享来源不重复转换。 */
    @Test
    void verifiedFeedbackIsTheLatestUserMessageWithoutChangingCanonicalHistory() {
        var properties = ContextMemoryFixtures.properties();
        var memory = mock(MessageMemory.class);
        var context = ContextMemoryFixtures.builder(memory, properties);
        String text = "终点改为学校南门。".repeat(80);
        var call = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("confirm", "function", "notifyUser", "{}"))).build();
        var feedback = ToolResponseMessage.builder().metadata(java.util.Map.of("userFeedback", true))
                .responses(List.of(new ToolResponseMessage.ToolResponse("confirm", "notifyUser", text))).build();
        List<Message> history = List.of(new UserMessage("先给我报价，暂不创建订单"), call, feedback);
        List<Message> view = context.build("指令", ContextMemoryFixtures.task("chat"), null, history, List.of());
        assertThat(view.getLast()).isInstanceOf(UserMessage.class);
        assertThat(view.getLast().getText()).isEqualTo(text);
        assertThat(view).filteredOn(ToolResponseMessage.class::isInstance).anySatisfy(message ->
                assertThat(((ToolResponseMessage) message).getResponses().getFirst().responseData()).contains("用户反馈").hasSizeLessThan(100));
        assertThat(feedback.getResponses().getFirst().responseData()).isEqualTo(text);
        assertThat(history).hasSize(3);
        assertThat(new ContextTokenBudget(properties).estimate(view, List.of())).isLessThanOrEqualTo(properties.getMaxInputTokens());
        verify(memory, never()).save(anyString(), anyString(), anyList());
        var sourced = ToolResponseMessage.builder().metadata(java.util.Map.of("userFeedback", true,
                com.fancy.taxiagent.agentbase.task.TaskMessages.SOURCE_MESSAGE, 1L)).responses(feedback.getResponses()).build();
        List<Message> sharedView = context.build("指令", ContextMemoryFixtures.task("chat"), null,
                List.of(new UserMessage(text), call, sourced), List.of());
        assertThat(sharedView).filteredOn(UserMessage.class::isInstance).hasSize(1);
    }
    /** 历史中完全相同的只读结果只携带一次正文，写操作结果和响应 ID 仍保留。 */
    @Test
    void repeatedCompleteReadResultsShareBodyWithoutDroppingProtocolIds() {
        var properties = ContextMemoryFixtures.properties();
        var toolView = new ToolResultView(properties, new ContextTokenBudget(properties));
        String data = "真实地点坐标、入口说明和完整候选。".repeat(20);
        var original = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("first", "geo", data),
                new ToolResponseMessage.ToolResponse("second", "geo", data),
                new ToolResponseMessage.ToolResponse("write", "createOrder", data))).build();
        var view = (ToolResponseMessage) toolView.normalize(List.of(original)).getFirst();
        assertThat(view.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
                .containsExactly("first", "second", "write");
        assertThat(view.getResponses().get(1).responseData()).contains("callId: first").hasSizeLessThan(data.length());
        assertThat(view.getResponses().getLast().responseData()).isEqualTo(data);
        assertThat(original.getResponses().get(1).responseData()).isEqualTo(data);
    }

    /** Schema 和工具参数均占用真实预算，不能只统计 getText。 */
    @Test
    void countsToolSchemasArgumentsAndResults() {
        var budget = new ContextTokenBudget(ContextMemoryFixtures.properties());
        var definition = mock(ToolDefinition.class);
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(definition);
        when(definition.name()).thenReturn("search");
        when(definition.description()).thenReturn("搜索");
        when(definition.inputSchema()).thenReturn("schema ".repeat(1000));
        var assistant = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("id", "function", "search", "参数 ".repeat(1000)))).build();
        var result = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("id", "search", "结果 ".repeat(1000)))).build();
        assertThat(budget.estimate(List.of(assistant, result), List.of(callback)))
                .isGreaterThan(budget.count(assistant.getText()) + 3000);
    }

    /** 热读、冷读和模型请求共用表示；用户原话与调用 ID 不被裁剪。 */
    @Test
    void modelViewIsBoundedAndDoesNotMutateHistory() {
        var properties = ContextMemoryFixtures.properties();
        properties.setToolResultMaxTokens(256);
        var budget = new ContextTokenBudget(properties);
        var toolView = new ToolResultView(properties, budget);
        var raw = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("large", "searchPOIsByKeyword", "地点坐标详情 ".repeat(2000)))).build();
        var call = AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("large", "function", "searchPOIsByKeyword", "{}"))).build();
        var history = new ArrayList<Message>(List.of(new UserMessage("终点改为南门，不要北门"), call, raw));
        var context = ContextMemoryFixtures.builder(mock(MessageMemory.class), properties);
        List<Message> view = context.build("固定指令", ContextMemoryFixtures.task("chat"), null, history, List.of());
        var visible = (ToolResponseMessage) view.getLast();
        assertThat(budget.count(visible.getResponses().getFirst().responseData())).isLessThanOrEqualTo(256);
        assertThat(history).containsExactly(new UserMessage("终点改为南门，不要北门"), call, raw);
        assertThat(raw.getResponses().getFirst().responseData()).hasSizeGreaterThan(10000);
        var parser = new MessageParser();
        assertThat(parser.unparse(parser.parse(toolView.normalize(raw))))
                .isEqualTo(toolView.normalize(raw));
        assertThat(view.getFirst().getText()).isEqualTo("固定指令");
    }

    /** 不可压缩的单条用户输入超出硬上限时，模型调用前明确拒绝。 */
    @Test
    void rejectsOversizedProtectedInputAndInvalidConfiguration() {
        var properties = ContextMemoryFixtures.properties();
        properties.setMaxInputTokens(3000);
        properties.setContextWindowTokens(8192);
        properties.setCompressionTriggerTokens(2500);
        properties.setCompressionTargetTokens(1800);
        properties.setSummaryMaxTokens(256);
        properties.setSummaryBatchTokens(1500);
        properties.afterPropertiesSet();
        var context = ContextMemoryFixtures.builder(mock(MessageMemory.class), properties);
        assertThatThrownBy(() -> context.build("指令", ContextMemoryFixtures.task("chat"), null,
                List.of(new UserMessage("很长的用户输入".repeat(3000))), List.of()))
                .isInstanceOf(ContextLimitException.class);
        properties.setResponseReserveTokens(8000);
        assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(IllegalArgumentException.class);
    }
}
