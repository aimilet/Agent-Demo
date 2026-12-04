/** Agent 的统一运行出口：显式管理真实完成、执行权、工具批次和检查点，替代自行结束 HTTP Sink。 */
package com.fancy.taxiagent.agentbase.execution;

import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ToolCallCache;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.agentbase.task.TaskContext;
import com.fancy.taxiagent.agentbase.task.TaskAssignment;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

public interface AgentRun {
    /** 在路由完成后的执行者事务内绑定任务，不能在同一请求中切换写目标。 */
    void bindTask(TaskContext context);
    /** 领域 Agent 使用服务端任务上下文，不从模型参数或单例字段取得任务身份。 */
    TaskContext task();
    /** 单专家处理整条原话，复合请求的专家额外收到有来源的子问题与依赖结果。 */
    TaskAssignment assignment();
    /** 共享原话已经持久化时，专家不能再追加第二条同样的用户消息。 */
    boolean hasSharedInput();
    /** 模型调用前原子预留父请求共享输入、输出和调用次数额度。 */
    void reserveModel(long inputTokens, long outputTokens);
    /** 发布业务事件，持久化实现负责合并高频文本块。 */
    void emit(AgentEvent event);
    /** 最终检查点保存后进入正常终态。 */
    void complete();
    /** 保存受控失败原因，并保护未知工具结果。 */
    void fail(Throwable failure);
    /** 模型、工具及状态写入前检查执行权和取消意图。 */
    void checkActive();
    /** 判断是否有需要在安全边界接收的普通新消息。 */
    boolean hasQueuedInput();
    /** 完整工具事实保存后让出给下一条新消息。 */
    boolean yieldIfQueued();
    /** 将短状态写入与执行代次核验放在同一事务。 */
    <T> T guarded(Supplier<T> work);
    /** 真正派发工具前检查停止状态，并跟踪写调用是否已返回。 */
    ToolCallCache.Result tool(AssistantMessage.ToolCall call, Supplier<ToolCallCache.Result> work);
    /** 工具批次和确认恢复进入临界段，完整事实保存后才能解除。 */
    void critical(List<Message> history, int originalSize, MessageMemory memory, Runnable work);
    /** 只保存尚未提交的历史增量，成功提交后回填权威消息 ID。 */
    void checkpoint(List<Message> history, int originalSize, MessageMemory memory);
    /** 原子保存确认状态和事件；已有新消息时返回 false。 */
    boolean pauseForConfirmation(AgentEvent event, Runnable saveWaitingState);
    /** 当前请求是否已经通过持久化确认版本校验。 */
    boolean isConfirmationResponse();
    /** 与用户反馈检查点一起提交确认消费标记。 */
    void consumeConfirmation();
    /** 跟踪模型订阅和真实回调退出，取消后不再推进旧运行。 */
    void subscribe(Flux<ChatResponse> stream, Consumer<ChatResponse> next, Runnable completed);
}
