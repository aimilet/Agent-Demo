/** 压缩回归测试：核对完整轮次、原文保护、来源验真、持久化游标及冷读取后的摘要恢复。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import com.fancy.taxiagent.mapper.ChatContextSnapshotMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryCompactionTest {
    private final ChatContextProperties properties = ContextMemoryFixtures.properties();
    private final ContextTokenBudget budget = new ContextTokenBudget(properties);
    private final MessageMemory memory = mock(MessageMemory.class);
    private final ChatModel model = mock(ChatModel.class);
    private final ContextSnapshotStore store = mock(ContextSnapshotStore.class);
    private final AtomicReference<ChatContextSnapshot> persisted =
            new AtomicReference<>(ContextMemoryFixtures.emptySnapshot("chat"));

    private ContextBuilder builder() {
        properties.setRecentTurns(2);
        properties.setSummaryMaxTokens(1024);
        var client = new MemoryModelClient(model, properties, budget);
        var generator = new ContextSummaryGenerator(properties, budget, client, new ObjectMapper(), new MessageParser());
        var dynamic = mock(DynamicContextProvider.class);
        when(dynamic.get(any(com.fancy.taxiagent.agentbase.task.TaskContext.class))).thenReturn("{}");
        when(store.loadTask(any())).thenAnswer(invocation -> persisted.get());
        when(store.advance(any(), anyLong(), any())).thenAnswer(invocation -> {
            ChatContextSnapshot expected = invocation.getArgument(0);
            assertThat(expected.getRevision()).isEqualTo(persisted.get().getRevision());
            ConversationSummary summary = invocation.getArgument(2);
            var next = ChatContextSnapshot.builder().chatId("chat").taskId(expected.getTaskId()).revision(expected.getRevision() + 1)
                    .coveredMessageId(invocation.getArgument(1)).summaryJson(summary.json()).build();
            persisted.set(next);
            return next;
        });
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(new Generation(
                new AssistantMessage("{\"overview\":\"历史查询已完成\",\"userStatements\":[],\"tools\":[]}"))))));
        var preferences = mock(PreferenceStore.class);
        when(preferences.context(anyString())).thenReturn("");
        return new ContextBuilder(properties, budget, new ToolResultView(properties, budget), memory, dynamic,
                new ObjectMapper(), store, new ContextCompactor(properties, budget, store, generator), preferences, ContextMemoryFixtures.taskHistory(memory));
    }

    private List<Message> longHistory() {
        List<Message> history = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            history.add(HistorySource.withId(new UserMessage(i == 0 ? "终点改为南门，不要北门" : "继续查询天气" + i), 2L * i + 1));
            history.add(HistorySource.withId(new AssistantMessage("irrelevant verbose history ".repeat(250)), 2L * i + 2));
        }
        history.add(new UserMessage("现在先等我，不要创建订单"));
        return history;
    }

    /** 模型遗漏的重要更正由原文保护层补上，压缩不能改变原始日志或丢掉最新要求。 */
    @Test
    void compactsClosedPrefixAndRestoresSourceCursorOnColdRead() {
        var context = builder();
        List<Message> history = longHistory();
        List<Message> original = List.copyOf(history);
        int size = budget.estimate(history, List.of());
        properties.setCompressionTriggerTokens(size - 1);
        properties.setCompressionTargetTokens(size * 2 / 3);
        List<Message> view = context.build("固定指令", ContextMemoryFixtures.task("chat"), null, history, List.of());
        assertThat(history).containsExactlyElementsOf(original);
        assertThat(persisted.get().getCoveredMessageId()).isGreaterThan(0L).isLessThan(8L);
        String summary = view.stream().filter(SystemMessage.class::isInstance)
                .map(Message::getText).filter(text -> text.contains("历史轮次的摘要")).findFirst().orElseThrow();
        assertThat(summary).contains("终点改为南门，不要北门", "messageId");
        assertThat(view.getLast().getText()).isEqualTo("现在先等我，不要创建订单");
        assertThat(budget.estimate(view, List.of())).isLessThan(size);
        long cursor = persisted.get().getCoveredMessageId();
        List<Message> tail = original.stream().filter(message -> HistorySource.id(message) > cursor).toList();
        when(memory.getPageAfter("1", "chat", cursor, properties.getHistoryReadPageSize())).thenReturn(tail);
        List<Message> reloaded = context.loadHistory(ContextMemoryFixtures.task("chat"));
        assertThat(reloaded).allSatisfy(message -> assertThat(HistorySource.id(message)).isGreaterThan(cursor));
        List<Message> resumed = context.build("固定指令", ContextMemoryFixtures.task("chat"), null, reloaded, List.of());
        assertThat(resumed.stream().map(Message::getText).toList()).anyMatch(text -> text.contains("南门"));
        var requests = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(model, atLeastOnce()).stream(requests.capture());
        assertThat(requests.getAllValues()).allSatisfy(prompt -> assertThat(budget.estimate(prompt.getInstructions(),
                List.of())).isLessThanOrEqualTo(properties.getSummaryBatchTokens()));
    }

    /** 待确认调用和结果必须整体保留，不从中间工具结果开始截取历史。 */
    @Test
    void incompleteAndRecentTurnsAreNotCompressible() {
        List<Message> history = new ArrayList<>(List.of(
                HistorySource.withId(new UserMessage("已经完成的查询"), 1),
                HistorySource.withId(new AssistantMessage("完成"), 2),
                HistorySource.withId(new UserMessage("叫车"), 3),
                HistorySource.withId(AssistantMessage.builder().content("").toolCalls(List.of(
                        new AssistantMessage.ToolCall("search", "function", "geo", "{}"),
                        new AssistantMessage.ToolCall("confirm", "function", "notifyUser", "{}"))).build(), 4),
                HistorySource.withId(ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse("search", "geo", "坐标"))).build(), 5),
                new UserMessage("新的请求")));
        var prefix = HistoryTurns.compressiblePrefix(history, 1);
        assertThat(prefix).hasSize(1);
        assertThat(prefix.getFirst()).extracting(HistorySource::id).containsExactly(1L, 2L);
        assertThatThrownBy(() -> HistoryTurns.requirePaired(history)).isInstanceOf(ContextLimitException.class);
        List<Message> paired = List.of(history.get(2), history.get(3), history.get(4),
                ToolResponseMessage.builder().responses(List.of(
                        new ToolResponseMessage.ToolResponse("confirm", "notifyUser", "终点改去南门"))).build());
        assertThatCode(() -> HistoryTurns.requirePaired(paired)).doesNotThrowAnyException();
    }

    /** 来源 ID 正确但原文不包含说明时也必须拒绝，不能把工具内容伪装成用户偏好。 */
    @Test
    void rejectsFabricatedUserStatementsAndToolReferences() {
        var client = mock(MemoryModelClient.class);
        var generator = new ContextSummaryGenerator(properties, budget, client, new ObjectMapper(), new MessageParser());
        when(client.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn(
                "{\"overview\":\"完成\",\"userStatements\":[{\"messageId\":1,\"quote\":\"以后默认专车\"}],\"tools\":[]}");
        List<Message> batch = List.of(HistorySource.withId(new UserMessage("查一下天气"), 1),
                HistorySource.withId(new AssistantMessage("完成"), 2));
        assertThatThrownBy(() -> generator.generate(ConversationSummary.empty(), batch))
                .isInstanceOf(ContextLimitException.class).hasMessageContaining("来源校验");
        when(client.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn(
                "{\"overview\":\"完成\",\"userStatements\":[],\"tools\":[{\"callId\":\"fake\",\"name\":\"geo\"}]}");
        assertThatThrownBy(() -> generator.generate(ConversationSummary.empty(), batch))
                .isInstanceOf(ContextLimitException.class);
    }

    /** 旧版本摘要任务不能覆盖并发推进后的游标。 */
    @Test
    void snapshotWriteRequiresBothVersionAndCursor() {
        var mapper = mock(ChatContextSnapshotMapper.class);
        var storage = new ContextSnapshotStore(mapper, mock(com.fancy.taxiagent.mapper.TaskContextSnapshotMapper.class));
        var old = ChatContextSnapshot.builder().chatId("chat").coveredMessageId(10L).revision(2L).summaryJson("").build();
        when(mapper.advance(eq("chat"), eq(10L), eq(2L), eq(20L), anyString())).thenReturn(0);
        assertThatThrownBy(() -> storage.advance(old, 20, ConversationSummary.empty()))
                .isInstanceOf(ContextLimitException.class).hasMessageContaining("同时发生更新");
        verify(mapper).advance(eq("chat"), eq(10L), eq(2L), eq(20L), anyString());
    }
}
