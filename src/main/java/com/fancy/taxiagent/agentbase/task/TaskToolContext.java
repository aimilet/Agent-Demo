/** 工具运行上下文：用户、聊天、任务及执行控制由服务器注入，模型不能更换工具的业务目标。 */
package com.fancy.taxiagent.agentbase.task;

import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fancy.taxiagent.constant.ToolContextKeyConstants;
import org.springframework.ai.chat.model.ToolContext;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

public final class TaskToolContext {
    private TaskToolContext() {}

    /** 四类 Agent 共用同一注入方式，当前任务身份必须与入口身份完全一致。 */
    public static Map<String, Object> data(AgentRun run, String userId, String chatId, Consumer<String> listener) {
        TaskContext task = run.task();
        if (!task.userId().equals(userId) || !task.chatId().equals(chatId)) throw new MailboxException("工具任务与会话归属不一致。");
        Map<String, Object> result = new HashMap<>();
        result.put(ToolContextKeyConstants.USER_ID, userId);
        result.put(ToolContextKeyConstants.CHAT_ID, chatId);
        result.put(ToolContextKeyConstants.TASK_ID, task.taskId());
        result.put(ToolContextKeyConstants.AGENT_RUN, run);
        if (listener != null) result.put(ToolContextKeyConstants.TOOL_LISTENER, listener);
        return result;
    }

    /** 运行实例是本地对象，不能由 JSON 参数提供或仅用一个任务 ID 替代。 */
    public static AgentRun run(ToolContext context) {
        if (context == null || !(context.getContext().get(ToolContextKeyConstants.AGENT_RUN) instanceof AgentRun run))
            throw new MailboxException("缺少工具执行上下文。");
        return run;
    }

    /** 归档已返回工具事实也校验任务身份，但不重新派发已经结束的业务操作。 */
    public static TaskContext task(ToolContext context) {
        TaskContext task = run(context).task();
        if (!task.userId().equals(context.getContext().get(ToolContextKeyConstants.USER_ID))
                || !task.chatId().equals(context.getContext().get(ToolContextKeyConstants.CHAT_ID))
                || !task.taskId().equals(context.getContext().get(ToolContextKeyConstants.TASK_ID)))
            throw new MailboxException("工具任务身份非法。");
        return task;
    }
}
