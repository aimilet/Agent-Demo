/** 上下文测试的运行端替身：隔离邮箱持久化，保留真实 Agent 工具循环、检查点和事件结束语义。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ToolCallCache;
import com.fancy.taxiagent.agentbase.task.TaskContext;
import com.fancy.taxiagent.agentbase.task.TaskMessages;
import com.fancy.taxiagent.agents.AgentStreamSupport;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class ContextMemoryAgentRun implements AgentRun {
    private final Sinks.Many<AgentEvent> output;
    private final String userId;
    private final String chatId;
    private TaskContext task;
    private int savedSize;
    private boolean finished;

    ContextMemoryAgentRun(Sinks.Many<AgentEvent> output, String userId, String chatId) {
        this(output, ContextMemoryFixtures.task(chatId));
    }

    /** 真实 Agent 入口只接受已经绑定的任务，确认测试必须显式给出对应状态。 */
    ContextMemoryAgentRun(Sinks.Many<AgentEvent> output, TaskContext task) {
        this.output = output;
        this.userId = task.userId();
        this.chatId = task.chatId();
        this.task = task;
    }

    @Override public void emit(AgentEvent event) { output.tryEmitNext(event); }
    @Override public void complete() { finished = true; output.tryEmitComplete(); }
    @Override public void fail(Throwable failure) { emit(AgentEvent.error(AgentStreamSupport.publicMessage(failure))); complete(); }
    @Override public void checkActive() { /* 邮箱代次由单独的真实运行测试验证。 */ }
    @Override public boolean hasQueuedInput() { return false; }
    @Override public boolean yieldIfQueued() { return finished; }
    @Override public <T> T guarded(Supplier<T> work) { return work.get(); }
    @Override public void bindTask(TaskContext context) { task = context; }
    @Override public TaskContext task() { return task; }
    @Override public com.fancy.taxiagent.agentbase.task.TaskAssignment assignment() { return null; }
    @Override public boolean hasSharedInput() { return false; }
    @Override public void reserveModel(long input, long output) { /* 共享额度由真实邮箱运行回归验证。 */ }
    @Override public ToolCallCache.Result tool(AssistantMessage.ToolCall call, Supplier<ToolCallCache.Result> work) { return work.get(); }

    /** 保留批次保存，测试异常仍原样交回真实 Agent 的错误出口。 */
    @Override public void critical(List<Message> history, int originalSize, MessageMemory memory, Runnable work) {
        work.run();
        checkpoint(history, originalSize, memory);
    }

    @Override public void checkpoint(List<Message> history, int originalSize, MessageMemory memory) {
        int from = Math.max(originalSize, savedSize);
        if (history.size() <= from) return;
        List<Message> saved = memory.save(userId, chatId, history.subList(from, history.size()).stream()
                .map(message -> TaskMessages.tag(message, task)).toList());
        if (saved == null || saved.size() != history.size() - from) throw new IllegalStateException("测试存储未完整返回已保存消息");
        for (int index = from; index < history.size(); index++) history.set(index, saved.get(index - from));
        savedSize = history.size();
    }

    @Override public boolean pauseForConfirmation(AgentEvent event, Runnable saveWaitingState) {
        saveWaitingState.run();
        emit(event);
        complete();
        return true;
    }
    @Override public boolean isConfirmationResponse() { return task.feedbackRequired(); }
    @Override public void consumeConfirmation() { /* 此测试替身不访问邮箱表。 */ }
    @Override public void subscribe(Flux<ChatResponse> stream, Consumer<ChatResponse> next, Runnable completed) {
        stream.subscribe(response -> { if (!finished) next.accept(response); }, this::fail,
                () -> { if (!finished) completed.run(); });
    }
}
