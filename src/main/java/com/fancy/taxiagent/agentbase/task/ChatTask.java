/** 持久化任务快照：逻辑任务状态、草稿版本及确认事实独立于 HTTP 请求和 Agent 对象。 */
package com.fancy.taxiagent.agentbase.task;

import java.util.Map;
import java.util.LinkedHashMap;

public record ChatTask(String taskId, String chatId, String userId, ChatIntent intent, Status status, String referenceTaskId,
        long revision, long draftRevision, long historyRevision, String confirmationId,
        String pendingCallId, Long approvedRevision, String orderId, boolean quarantined,
        Map<String, String> state) {
    public enum Status { ACTIVE, WAITING_CONFIRMATION, COMPLETED, CANCELLED }

    public ChatTask { state = Map.copyOf(state); }

    /** 返回调用方需要的任务身份与订单事实，内部授权标记不作为模型或前端的写凭据。 */
    public Map<String, Object> view() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", taskId);
        result.put("intent", intent.name());
        result.put("status", quarantined ? "QUARANTINED" : status.name());
        result.put("version", draftRevision);
        if (referenceTaskId != null) result.put("referenceTaskId", referenceTaskId);
        if (confirmationId != null) result.put("confirmationId", confirmationId);
        if (orderId != null) result.put("orderId", orderId);
        Map<String, String> facts = new LinkedHashMap<>(state);
        facts.keySet().removeIf(key -> key.startsWith("Ready") || key.equals("MONGO_TRACE_ID"));
        result.put("facts", facts);
        return result;
    }
}
