/** 工具运行键：身份和执行控制只由后端注入，供领域 Agent 与工具共享。 */
package com.fancy.taxiagent.constant;

public final class ToolContextKeyConstants {
    public static final String TASK_ID = "taskId";
    public static final String AGENT_RUN = "agentRun";

    private ToolContextKeyConstants() {
    }

    public static final String TOOL_LISTENER = "toolListener";
    public static final String USER_ID = "userId";
    public static final String CHAT_ID = "chatId";
}
