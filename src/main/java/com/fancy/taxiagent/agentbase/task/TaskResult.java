/** 专家结果：区分子运行终态和业务任务状态，确认与真实订单引用只取权威任务存储。 */
package com.fancy.taxiagent.agentbase.task;

import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import java.util.Map;

public record TaskResult(int nodeIndex, String taskId, ChatIntent intent, ChatMailboxStore.Status status,
        String reply, long lastMessageId, Map<String, Object> task) {
    public TaskResult { task = Map.copyOf(task); }
    /** 等待报价确认仍可提供只读草稿事实，不代表真实订单已经创建。 */
    public boolean usable() { return status == ChatMailboxStore.Status.COMPLETED || status == ChatMailboxStore.Status.WAITING_CONFIRMATION; }
}
