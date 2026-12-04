/** 上下文测试装配：共用真实预算与模型视图，只替换业务之外的模型和存储边界。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.model.ChatModel;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

final class ContextMemoryFixtures {
    private ContextMemoryFixtures() {}

    static ChatContextProperties properties() {
        var properties = new ChatContextProperties();
        properties.afterPropertiesSet();
        return properties;
    }

    /** 真实构建器不会因缺少数据库连接而掩盖工具循环和预算断言。 */
    static ContextBuilder builder(MessageMemory memory, ChatContextProperties properties) {
        var preferences = mock(PreferenceStore.class);
        when(preferences.context(anyString())).thenReturn("");
        return builder(memory, properties, preferences);
    }

    static ContextBuilder builder(MessageMemory memory, ChatContextProperties properties, PreferenceStore preferences) {
        return builder(memory, properties, preferences, taskHistory(memory));
    }

    /** 任务存储替身仅转接原有历史夹具，预算与压缩逻辑仍走生产实现。 */
    static ContextBuilder builder(MessageMemory memory, ChatContextProperties properties, PreferenceStore preferences,
            ChatTaskStore tasks) {
        var budget = new ContextTokenBudget(properties);
        var dynamic = mock(DynamicContextProvider.class);
        when(dynamic.get(any(TaskContext.class))).thenReturn("动态上下文：{}");
        var snapshots = mock(ContextSnapshotStore.class);
        when(snapshots.loadTask(any())).thenAnswer(invocation -> {
            TaskContext context = invocation.getArgument(0);
            var snapshot = emptySnapshot(context.chatId());
            snapshot.setTaskId(context.taskId());
            return snapshot;
        });
        var model = new MemoryModelClient(mock(ChatModel.class), properties, budget);
        var generator = new ContextSummaryGenerator(properties, budget, model, new ObjectMapper(), new MessageParser());
        return new ContextBuilder(properties, budget, new ToolResultView(properties, budget),
                memory, dynamic, new ObjectMapper(), snapshots,
                new ContextCompactor(properties, budget, snapshots, generator), preferences, tasks);
    }

    /** 独立测试显式指定任务身份，避免仍按整个聊天读取的假通过。 */
    static TaskContext task(String chatId) {
        return new TaskContext("1", chatId, "request", "task_" + chatId, ChatIntent.DAILY, TaskAction.QUERY,
                null, null, 0, false);
    }

    static ChatTaskStore taskHistory(MessageMemory memory) {
        var tasks = mock(ChatTaskStore.class);
        when(tasks.page(any(), anyLong(), anyInt())).thenAnswer(invocation -> {
            TaskContext context = invocation.getArgument(0);
            return memory.getPageAfter(context.userId(), context.chatId(), invocation.getArgument(1), invocation.getArgument(2));
        });
        return tasks;
    }

    static ChatContextSnapshot emptySnapshot(String chatId) {
        return ChatContextSnapshot.builder().chatId(chatId).coveredMessageId(0L).summaryJson("").revision(0L).build();
    }

    /** 等待真实异步回调完成，再断言模型调用和已保存消息。 */
    static List<AgentEvent> awaitCompletion(Sinks.Many<AgentEvent> sink) {
        return sink.asFlux().collectList().block(Duration.ofSeconds(10));
    }
}
