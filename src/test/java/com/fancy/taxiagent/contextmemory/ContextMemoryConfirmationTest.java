/** 订单确认回归测试：从真实 Agent 入口验证混合工具批次、反馈归档与非法恢复。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.HistorySource;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.tool.*;
import com.fancy.taxiagent.agents.OrderAgent;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryConfirmationTest {
    private final ChatModel model = mock(ChatModel.class);
    private final MessageMemory memory = mock(MessageMemory.class);
    private final ChatTaskStore tasks = mock(ChatTaskStore.class);
    private final OrderTool order = mock(OrderTool.class);
    private final ToolRepPointerTool pointer = mock(ToolRepPointerTool.class);
    private final POISearchTool poi = mock(POISearchTool.class);
    private final OrderAgent agent = new OrderAgent(model, memory,
            ContextMemoryFixtures.builder(memory, ContextMemoryFixtures.properties()), tasks, new ObjectMapper(),
            order, poi, pointer, mock(TrafficTool.class), mock(UserPOISearchTool.class), mock(GeoRegeoTool.class));
    private TaskContext active() {
        return new TaskContext("1", "chat", "request", "order", ChatIntent.ORDER, TaskAction.CONTINUE, null, null, 0, false);
    }
    private TaskContext feedback() {
        return new TaskContext("1", "chat", "request", "order", ChatIntent.ORDER, TaskAction.UPDATE, null, "quote", 0, true);
    }
    private ChatTask snapshot(boolean waiting) {
        return new ChatTask("order", "chat", "1", ChatIntent.ORDER,
                waiting ? ChatTask.Status.WAITING_CONFIRMATION : ChatTask.Status.ACTIVE,
                null, 0, 1, 0, waiting ? "quote" : null, waiting ? "confirm" : null,
                null, null, false, java.util.Map.of("EST_PRICE", "20", "ReadyforConfirm", "true"));
    }

    /** 只替换外部模型和存储，保留 Agent 的真实工具循环。 */
    @SuppressWarnings("unchecked")
    @BeforeEach
    void prepare() {
        when(tasks.get("1", "chat", "order")).thenReturn(snapshot(false));
        when(order.notifyUser(any())).thenReturn("");
        when(memory.save(anyString(), anyString(), anyList())).thenAnswer(invocation -> invocation.getArgument(2));
    }

    /** 确认前已执行的结果不能丢失，确认后的写操作应保持未执行。 */
    @Test
    void mixedToolBatchKeepsResultsAndStopsAtConfirmation() {
        var calls = List.of(new AssistantMessage.ToolCall("search", "function", "searchPOIsByKeyword", "{\"keyword\":\"车站\"}"),
                new AssistantMessage.ToolCall("confirm", "function", "notifyUser", "{}"),
                new AssistantMessage.ToolCall("create", "function", "createOrder", "{}"));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                new Generation(AssistantMessage.builder().content("").toolCalls(calls).build())))));
        when(poi.searchPOIsByKeyword(anyString(), isNull(), any())).thenReturn("搜索结果");
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        agent.invoke(new ContextMemoryAgentRun(sink, active()), "chat", "1", "帮我叫车");
        ContextMemoryFixtures.awaitCompletion(sink);
        var saved = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(memory, atLeastOnce()).save(eq("1"), eq("chat"), saved.capture());
        List<?> messages = saved.getAllValues().stream().flatMap(value -> ((List<?>) value).stream()).toList();
        var response = messages.stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
        assertThat(response.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
                .containsExactly("search", "create");
        verify(order, never()).createOrder(any());
        verify(tasks).publishConfirmation(eq(active()), eq("request"), eq("confirm"));
    }

    /** 找不到待确认调用时，不能消费任务确认。 */
    @Test
    void invalidResumeDoesNotConsumeTaskConfirmation() {
        when(tasks.get("1", "chat", "order")).thenReturn(snapshot(true));
        assertThatThrownBy(() -> agent.resume(new ContextMemoryAgentRun(Sinks.many().unicast().onBackpressureBuffer(), feedback()),
                "chat", "1", "终点改为南门")).isInstanceOf(com.fancy.taxiagent.agentbase.execution.MailboxException.class);
        verify(tasks, never()).acceptFeedback(any(), anyString());
    }

    /** 反馈聊天日志写入失败时，不继续调用模型；真实事务回滚另由邮箱任务测试验证。 */
    @Test
    void failedFeedbackPersistenceDoesNotContinueToModel() {
        when(tasks.get("1", "chat", "order")).thenReturn(snapshot(true));
        when(memory.getPageAfter("1", "chat", 0, 256)).thenReturn(List.of(HistorySource.withId(
                AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("confirm", "function", "notifyUser", "{}"))).build(), 1)));
        when(memory.save(anyString(), anyString(), anyList())).thenThrow(new IllegalStateException("写入失败"));
        assertThatThrownBy(() -> agent.resume(new ContextMemoryAgentRun(Sinks.many().unicast().onBackpressureBuffer(), feedback()), "chat", "1", "确认"))
                .isInstanceOf(IllegalStateException.class);
        verify(model, never()).stream(any(Prompt.class));
    }

    /** 反馈已经原子落库后的普通任务接续不重复写入同一工具响应。 */
    @Test
    void interruptedSavedFeedbackResumesWithoutDuplicateResponse() {
        when(tasks.get("1", "chat", "order")).thenReturn(snapshot(false));
        var call = HistorySource.withId(AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("confirm", "function", "notifyUser", "{}"))).build(), 1);
        var feedback = HistorySource.withId(ToolResponseMessage.builder().metadata(java.util.Map.of("userFeedback", true))
                .responses(List.of(new ToolResponseMessage.ToolResponse("confirm", "notifyUser", "终点改为南门"))).build(), 2);
        when(memory.getPageAfter("1", "chat", 0, 256)).thenReturn(List.of(call, feedback));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                new Generation(new AssistantMessage("已更新，请确认"))))));
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        agent.invoke(new ContextMemoryAgentRun(sink, active()), "chat", "1", "继续这单");
        ContextMemoryFixtures.awaitCompletion(sink);
        verify(pointer, never()).recordCalling(anyString(), anyString(), any());
        var saved = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(memory, atLeastOnce()).save(eq("1"), eq("chat"), saved.capture());
        assertThat(saved.getAllValues().stream().flatMap(value -> ((List<?>) value).stream()).toList())
                .noneMatch(ToolResponseMessage.class::isInstance);
    }

    /** 用户反馈既进入合法工具结果消息，也进入完整结果归档。 */
    @Test
    void resumeArchivesFeedbackBeforeContinuing() {
        when(tasks.get("1", "chat", "order")).thenReturn(snapshot(true));
        when(memory.getPageAfter("1", "chat", 0, 256)).thenReturn(List.of(HistorySource.withId(
                AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("confirm", "function", "notifyUser", "{}"))).build(), 1)));
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(
                new Generation(new AssistantMessage("请确认修改后的参数"))))));
        Sinks.Many<AgentEvent> sink = Sinks.many().unicast().onBackpressureBuffer();
        agent.resume(new ContextMemoryAgentRun(sink, feedback()), "chat", "1", "终点改为南门");
        ContextMemoryFixtures.awaitCompletion(sink);
        verify(pointer).recordCalling(eq("confirm"), eq("终点改为南门"), any());
        var prompt = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(prompt.capture());
        var feedback = prompt.getValue().getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(response -> response.getResponses().stream()).toList();
        assertThat(feedback).extracting(ToolResponseMessage.ToolResponse::responseData)
                .anyMatch(text -> text.contains("用户反馈"));
        assertThat(prompt.getValue().getInstructions()).filteredOn(UserMessage.class::isInstance)
                .extracting(Message::getText).contains("终点改为南门");
    }
}
