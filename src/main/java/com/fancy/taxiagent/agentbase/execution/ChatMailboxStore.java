/** 会话邮箱的持久化边界：请求、执行代次和事件在同一权威存储中协调，供调度器与 AgentRun 使用。 */
package com.fancy.taxiagent.agentbase.execution;

import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.agentbase.task.TaskContext;
import com.fancy.taxiagent.agentbase.task.TaskResult;
import org.springframework.ai.chat.messages.Message;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

public interface ChatMailboxStore {
    enum Kind { CHAT, RESUME, ORDER, DAILY }
    enum Status {
        QUEUED, RUNNING, COMPLETED, YIELDED, WAITING_CONFIRMATION, FAILED, INTERRUPTED, CANCELLED;
        public boolean terminal() { return this != QUEUED && this != RUNNING; }
    }
    record Command(String requestId, String chatId, String userId, String prompt, Kind kind, String confirmationId,
                   String taskId, String intentHint) {}
    record Request(long id, Command command, Status status, String failure, long lastEvent) {}
    record Claim(Request request, String owner, long epoch) {}
    record Event(long sequence, AgentEvent value) {}
    record Page(Request request, List<Event> events) {}

    /** 对齐权威会话 ID，避免大小写别名形成独立执行键。 */
    String canonicalChat(String userId, String chatId);
    /** 按用户范围读取已有请求身份。 */
    Optional<Request> find(String userId, String requestId);
    /** 原子完成去重、会话归属、确认版本、容量校验和可靠入队。 */
    Request enqueue(Command command, int capacity);
    /** 有界结束超出等待期限且尚未执行的请求。 */
    void expirePending(int maxWaitSeconds, int limit);
    /** 枚举可领取或需要处理失效租约的会话。 */
    List<String> pendingChats(int limit);
    /** 处理旧租约后领取队头，工具结果未知时隔离会话。 */
    Optional<Claim> claim(String chatId, String owner, int leaseSeconds, int maxWaitSeconds);
    /** 仅当前有效、未取消的执行代次可以续租。 */
    boolean heartbeat(Claim claim, int leaseSeconds);
    /** 查看新普通消息，不将确认入口当作新一轮修正。 */
    boolean hasQueuedInput(Claim claim);
    /** 未进入临界段收尾时，失权或取消必须停止后续动作。 */
    void requireOwner(Claim claim);
    /** 记录实际路由与任务历史版本，输入提示不能直接成为执行目标。 */
    void bindTask(Claim claim, TaskContext context);
    /** 在聊天检查点事务中提交任务消息关联。 */
    void linkTaskMessages(Claim claim, TaskContext context, List<Message> saved);
    /** 持久化复合计划及经过归属校验的子任务绑定。 */
    void bindChildren(Claim claim, String plan, List<TaskContext> contexts);
    /** 保存共享原话来源，检查点和任务关联仍在同一所有者事务中提交。 */
    void bindInput(Claim claim, long messageId);
    /** 校验子运行身份与历史版本，不允许更换父请求执行代次。 */
    void requireChild(Claim claim, int index, TaskContext context);
    /** 子运行开始与结束不会结束父请求。 */
    void startChild(Claim claim, int index, TaskContext context);
    TaskResult finishChild(Claim claim, int index, TaskContext context, Status status, String reply, long lastMessageId, boolean finishing);
    /** 一个父请求的全部专家共同消耗持久化额度，读取缓存的路由不消耗模型额度。 */
    void reserveBudget(Claim claim, long input, long output, int modelCalls, int toolCalls, long maxInput, long maxOutput, int maxModels, int maxTools);
    /** 短事务内保护状态写入；旧执行者只能补齐自己的临界段事实。 */
    <T> T guarded(Claim claim, boolean finishingCriticalSection, Supplier<T> work);
    /** 工具派发或确认恢复前持久化临界段。 */
    void beginCritical(Claim claim);
    /** 同一代次真实结束并保存完整事实后，才可解除临界段或隔离。 */
    void endCritical(Claim claim, boolean safe);
    /** 与已接受反馈的历史检查点原子保存消费标记。 */
    void consumeConfirmation(Claim claim);
    /** 检查执行代次后按序写入事件并限制累计字符数。 */
    void appendEvents(Claim claim, List<AgentEvent> events, int maxChars);
    /** 原子保存终态、确认版本和执行权释放或隔离。 */
    void finish(Claim claim, Status status, String failure, String confirmationId, boolean quarantine);
    /** 按用户和游标读取有界持久化事件页面。 */
    Page page(String userId, String requestId, long after, int limit);
    /** 排队取消直接结束；活动取消保存停止意图。 */
    void cancel(String userId, String requestId);
}
