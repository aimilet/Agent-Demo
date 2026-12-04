/** 单轮路由结果：每次只选择一个专家，任务身份仍需存储层归属与业务状态校验。 */
package com.fancy.taxiagent.agentbase.task;

public record TaskDecision(ChatIntent intent, TaskAction action, String taskId) {}
