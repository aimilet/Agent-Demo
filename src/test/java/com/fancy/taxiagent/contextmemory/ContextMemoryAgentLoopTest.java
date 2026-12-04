/** Agent 工具循环测试：从真实入口核对每次请求的预算、只读去重和工具结果 ID 配对。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.tool.*;
import com.fancy.taxiagent.agents.DailyAgent;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;

import static com.fancy.taxiagent.config.ChatProperties.DAILY_AGENT_SYS_PROMPT;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryAgentLoopTest {
    /** 工具原文归档失败时也要结束异步流，不能持久化尚未配对的半个调用组。 */
    @Test
    void archiveFailureEndsLoopWithoutPersistingBrokenGroup() {
        var context = ContextMemoryFixtures.builder(memory, ContextMemoryFixtures.properties());
        when(model.stream(any(Prompt.class))).thenReturn(call("first", "{\"address\":\"南门\",\"city\":\"北京\"}"));
        when(geo.geo(anyString(), anyString(), any())).thenReturn("真实结果");
        doThrow(new IllegalStateException("归档失败")).when(pointer).recordCalling(anyString(), anyString(), any());
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        agent(context).invoke(new ContextMemoryAgentRun(sink, "1", "chat"), "chat", "1", "查询南门");
        assertThat(ContextMemoryFixtures.awaitCompletion(sink)).anySatisfy(event ->
                assertThat(event.type()).isEqualTo("error"));
        var persisted = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(memory).save(eq("1"), eq("chat"), persisted.capture());
        assertThat(persisted.getValue()).allMatch(UserMessage.class::isInstance);
    }

    private final ChatModel model = mock(ChatModel.class);
    private final MessageMemory memory = mock(MessageMemory.class);
    private final CurWeatherTool weather = mock(CurWeatherTool.class);
    private final GeoRegeoTool geo = mock(GeoRegeoTool.class);
    private final POISearchTool poi = mock(POISearchTool.class);
    private final UserPOITool userPoi = mock(UserPOITool.class);
    private final DailyTool daily = mock(DailyTool.class);
    private final ToolRepPointerTool pointer = mock(ToolRepPointerTool.class);
    private final POIAroundTool around = mock(POIAroundTool.class);

    /** 存储替身遵守 MessageMemory 返回完整已保存消息的契约。 */
    @BeforeEach
    void savedMessages() {
        when(memory.save(anyString(), anyString(), anyList())).thenAnswer(invocation -> invocation.getArgument(2));
    }

    private DailyAgent agent(ContextBuilder context) {
        return new DailyAgent(model, memory, context, new ObjectMapper(), weather, geo, poi,
                userPoi, daily, pointer, around);
    }

    private Flux<ChatResponse> call(String id, String arguments) {
        return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", "geo", arguments))).build()))));
    }

    /** 相同读取只执行一次，每个 callId 都有对应响应和完整结果归档。 */
    @Test
    void duplicateReadCallKeepsProtocolAndArchivesEachId() {
        var properties = ContextMemoryFixtures.properties();
        properties.setToolResultMaxTokens(256);
        var context = ContextMemoryFixtures.builder(memory, properties);
        when(model.stream(any(Prompt.class))).thenReturn(call("first", "{\"address\":\"南门\",\"city\":\"北京\"}"),
                call("second", "{\"city\":\"北京\",\"address\":\"南门\"}"),
                Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("已找到南门"))))));
        String raw = "南门坐标真实数据。".repeat(1000);
        when(geo.geo(anyString(), anyString(), any())).thenReturn(raw);
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        agent(context).invoke(new ContextMemoryAgentRun(sink, "1", "chat"), "chat", "1", "查一下南门位置");
        ContextMemoryFixtures.awaitCompletion(sink);
        verify(geo).geo(eq("南门"), eq("北京"), any());
        verify(pointer).recordCalling(eq("first"), eq(raw), any());
        verify(pointer).recordCalling(eq("second"), eq(raw), any());
        var prompts = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(3)).stream(prompts.capture());
        var responses = prompts.getAllValues().getLast().getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream()).toList();
        assertThat(responses).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("first", "second");
        assertThat(responses.getLast().responseData()).contains("callId: first");
        assertThat(responses).allSatisfy(response -> assertThat(new ContextTokenBudget(properties)
                .count(response.responseData())).isLessThanOrEqualTo(256));
    }

    /** 第一次请求能放下也不能跳过后续预算检查，过长参数必须在下一次模型调用前停止。 */
    @Test
    void toolIterationCannotBypassHardInputBudget() {
        var properties = ContextMemoryFixtures.properties();
        var context = ContextMemoryFixtures.builder(memory, properties);
        List<ToolCallback> callbacks = List.of(ToolCallbacks.from(weather, geo, poi, userPoi, daily, pointer, around));
        var budget = new ContextTokenBudget(properties);
        int initialSize = budget.estimate(context.build(DAILY_AGENT_SYS_PROMPT, ContextMemoryFixtures.task("chat"), null,
                List.of(new UserMessage("查询南门")), callbacks), callbacks);
        properties.setMaxInputTokens(initialSize + 50);
        when(model.stream(any(Prompt.class))).thenReturn(call("large", "{\"address\":\""
                + "很长的地点描述".repeat(500) + "\",\"city\":\"北京\"}"));
        when(geo.geo(anyString(), anyString(), any())).thenReturn("已查到");
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        agent(context).invoke(new ContextMemoryAgentRun(sink, "1", "chat"), "chat", "1", "查询南门");
        assertThat(ContextMemoryFixtures.awaitCompletion(sink)).isNotEmpty();
        verify(model).stream(any(Prompt.class));
        verify(memory, atLeastOnce()).save(eq("1"), eq("chat"), anyList());
    }
}
