/** 请求绑定的任务上下文：身份及历史版本不可变，业务状态从权威任务存储按需读取。 */
package com.fancy.taxiagent.agentbase.task;

public record TaskContext(String userId, String chatId, String requestId, String taskId,
        ChatIntent intent, TaskAction action, String referenceTaskId, String confirmationId,
        long historyRevision, boolean feedbackRequired) {
    /** 只读询问可以引用订单事实，不能因此获得订单任务的写权限。 */
    public boolean order() { return intent == ChatIntent.ORDER; }
    /** 与计划和工具分发共用能力判定，避免日常询价与地点管理混为一类。 */
    public boolean readOnly() { return TaskToolPolicy.readOnly(intent, action); }
}
