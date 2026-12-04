/** 任务消息标记：只复制元数据，不修改原始消息，权威 ID 仍由 MySQL 写入后回填。 */
package com.fancy.taxiagent.agentbase.task;

import com.fancy.taxiagent.agentbase.memory.HistorySource;
import org.springframework.ai.chat.messages.*;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class TaskMessages {
    public static final String TASK_ID = "chatTaskId";
    public static final String INTENT = "chatIntent";
    public static final String SHARED_TASKS = "sharedTaskIds";
    public static final String SHARED_REQUEST = "sharedRequestId";
    public static final String SHARED_QUESTIONS = "sharedTaskQuestions";
    public static final String SOURCE_MESSAGE = "sourceMessageId";
    public static final String INTERNAL_CHILD = "internalChild";
    private TaskMessages() {}

    /** 新消息不能采用模型提供的历史 ID 或任务标记。 */
    public static Message tag(Message source, TaskContext context) {
        var metadata = new HashMap<>(source.getMetadata());
        metadata.remove(HistorySource.MESSAGE_ID);
        metadata.remove(SHARED_TASKS);
        metadata.remove(SHARED_REQUEST);
        metadata.remove(SHARED_QUESTIONS);
        metadata.remove(SOURCE_MESSAGE);
        metadata.remove(INTERNAL_CHILD);
        metadata.put(TASK_ID, context.taskId());
        metadata.put(INTENT, context.intent().name());
        if (source instanceof UserMessage user) return UserMessage.builder().text(user.getText()).metadata(metadata).build();
        if (source instanceof AssistantMessage assistant) return AssistantMessage.builder().content(assistant.getText())
                .toolCalls(assistant.getToolCalls()).properties(metadata).build();
        if (source instanceof ToolResponseMessage tool) return ToolResponseMessage.builder().responses(tool.getResponses()).metadata(metadata).build();
        return SystemMessage.builder().text(source.getText()).metadata(metadata).build();
    }

    /** 共享原话只创建一次；只读子问题随真实任务绑定保存，写任务始终使用原话判断参数与授权。 */
    public static Message sharedUser(String original, TaskContext parent, List<TaskContext> contexts, List<String> questions) {
        if (contexts.isEmpty() || contexts.size() > 4 || questions == null || questions.size() != contexts.size())
            throw new IllegalArgumentException("子问题与任务绑定数量不一致");
        Map<String, String> scoped = new LinkedHashMap<>();
        for (int index = 0; index < contexts.size(); index++) {
            String question = questions.get(index);
            if (question == null || question.isBlank() || question.length() > 2048)
                throw new IllegalArgumentException("子问题内容非法");
            if (contexts.get(index).readOnly()) scoped.put(contexts.get(index).taskId(), question);
        }
        List<String> ids = java.util.stream.Stream.concat(java.util.stream.Stream.of(parent), contexts.stream())
                .filter(context -> !context.feedbackRequired()).map(TaskContext::taskId).distinct().toList();
        return UserMessage.builder().text(original).metadata(Map.of(TASK_ID, parent.taskId(), INTENT, parent.intent().name(),
                SHARED_TASKS, ids, SHARED_REQUEST, parent.requestId(), SHARED_QUESTIONS, Map.copyOf(scoped))).build();
    }

    public static boolean shared(Message source, TaskContext context) {
        Object ids = source.getMetadata().get(SHARED_TASKS);
        return source instanceof UserMessage && context.requestId().equals(source.getMetadata().get(SHARED_REQUEST))
                && ids instanceof List<?> tasks && tasks.size() <= 5 && tasks.contains(context.taskId());
    }

    /** 任务历史和摘要使用已分配的查询原文视图，保留权威来源 ID；完整共享原话仍供聊天展示与写任务读取。 */
    public static Message view(Message source, TaskContext context) {
        if (!(source instanceof UserMessage) || !(source.getMetadata().get(SHARED_TASKS) instanceof List<?> ids)
                || !ids.contains(context.taskId())) return source;
        var metadata = new HashMap<>(source.getMetadata());
        metadata.put(TASK_ID, context.taskId()); metadata.put(INTENT, context.intent().name());
        String text = source.getText();
        Object questions = metadata.remove(SHARED_QUESTIONS);
        if (questions instanceof Map<?, ?> scoped && scoped.containsKey(context.taskId())) {
            if (!(scoped.get(context.taskId()) instanceof String question) || question.isBlank() || question.length() > 2048)
                throw new IllegalStateException("共享任务子问题格式非法");
            text = question;
        }
        return UserMessage.builder().text(text).metadata(metadata).build();
    }
}
