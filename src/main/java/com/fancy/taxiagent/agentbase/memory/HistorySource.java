/** 历史来源：将 MySQL 消息 ID 附加到消息元数据，支持摘要覆盖和偏好提取的可验证游标。 */
package com.fancy.taxiagent.agentbase.memory;

import org.springframework.ai.chat.messages.*;

import java.util.HashMap;
import java.util.List;

public final class HistorySource {
    public static final String MESSAGE_ID = "historyMessageId";

    private HistorySource() {}

    public static long id(Message message) {
        Object value = message.getMetadata().get(MESSAGE_ID);
        return value instanceof Number number ? number.longValue() : 0L;
    }

    /** 创建新的消息实例，不修改已交给缓存或 Agent 的对象。 */
    public static Message withId(Message message, long id) {
        var metadata = new HashMap<>(message.getMetadata());
        metadata.put(MESSAGE_ID, id);
        if (message instanceof UserMessage user) {
            return UserMessage.builder().text(user.getText()).metadata(metadata).build();
        }
        if (message instanceof AssistantMessage assistant) {
            return AssistantMessage.builder().content(assistant.getText()).toolCalls(assistant.getToolCalls())
                    .properties(metadata).build();
        }
        if (message instanceof ToolResponseMessage response) {
            return ToolResponseMessage.builder().responses(response.getResponses()).metadata(metadata).build();
        }
        return SystemMessage.builder().text(message.getText()).metadata(metadata).build();
    }

    /** 用户文本包括确认页反馈；普通工具返回不能成为用户偏好的证据。 */
    public static List<String> userTexts(Message message) {
        if (message instanceof UserMessage user) {
            return List.of(user.getText());
        }
        if (message instanceof ToolResponseMessage response
                && Boolean.TRUE.equals(response.getMetadata().get("userFeedback"))) {
            return response.getResponses().stream().filter(item -> "notifyUser".equals(item.name()))
                    .map(ToolResponseMessage.ToolResponse::responseData).toList();
        }
        return List.of();
    }
}
