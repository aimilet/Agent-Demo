/** 子任务输入分配：原话保留在共享用户消息中，子问题与有来源结果只用于限定当前专家职责。 */
package com.fancy.taxiagent.agentbase.task;

import java.util.List;

public record TaskAssignment(String question, long sourceMessageId, List<TaskResult> dependencies) {
    public TaskAssignment { dependencies = List.copyOf(dependencies); }
}
