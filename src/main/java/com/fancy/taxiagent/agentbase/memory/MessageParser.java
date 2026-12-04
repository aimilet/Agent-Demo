/** 消息序列化：保留角色、工具协议与用户确认反馈，供各层历史缓存共同使用。 */
package com.fancy.taxiagent.agentbase.memory;

import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.*;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@Slf4j
public class MessageParser {
    public String parse(Message message){
        MessageType type = message.getMessageType();
        switch (type){
            case USER: {
                UserMessage userMessage = (UserMessage) message;
                JSONObject json = new JSONObject()
                        .fluentPut("type", "USER")
                        .fluentPut("content", userMessage.getText())
                        .fluentPut("metadata", userMessage.getMetadata() == null ? new HashMap<>() : userMessage.getMetadata());
                return json.toJSONString();
            }
            case ASSISTANT: {
                AssistantMessage assistantMessage = (AssistantMessage) message;
                JSONObject json = new JSONObject()
                        .fluentPut("type", "ASSISTANT")
                        .fluentPut("tool_calls", assistantMessage.getToolCalls() == null ? List.of() : assistantMessage.getToolCalls())
                        .fluentPut("content", message.getText())
                        .fluentPut("metadata", message.getMetadata() == null ? new HashMap<>() : message.getMetadata());
                return json.toJSONString();
            }
            case TOOL: {
                ToolResponseMessage toolResponseMessage = (ToolResponseMessage) message;
                JSONObject json = new JSONObject()
                        .fluentPut("type", "TOOL")
                        // 有界表示由 ToolResultView 统一生成，序列化不再偷偷改成纯指针。
                        .fluentPut("responses", toolResponseMessage.getResponses())
                        .fluentPut("metadata", message.getMetadata() == null ? new HashMap<>() : message.getMetadata());
                return json.toJSONString();
            }
            case SYSTEM: {
                SystemMessage systemMessage = (SystemMessage) message;
                JSONObject json = new JSONObject()
                        .fluentPut("type", "SYSTEM")
                        .fluentPut("content", systemMessage.getText());
                return json.toJSONString();
            }
            default: {
                log.error("unknown message type: {}", type);
                return null;
            }
        }
    }

    public Message unparse(String jsonStr){
        JSONObject json = JSONObject.parseObject(jsonStr);
        MessageType type = MessageType.valueOf(json.getString("type"));
        switch (type){
            case USER: {
                Map<String, Object> metadata = parseMetadata(json);
                return UserMessage.builder()
                        .text(json.getString("content"))
                        .metadata(metadata)
                        .build();
            }
            case ASSISTANT: {
                Map<String, Object> metadata = parseMetadata(json);
                return AssistantMessage.builder()
                        .content(json.getString("content"))
                        .toolCalls(json.getJSONArray("tool_calls") == null ? List.of() : json.getJSONArray("tool_calls").toJavaList(AssistantMessage.ToolCall.class))
                        .properties(metadata)
                        .build();
            }
            case TOOL: {
                Map<String, Object> metadata = parseMetadata(json);
                return ToolResponseMessage.builder()
                        .responses(json.getJSONArray("responses") == null ? List.of() : json.getJSONArray("responses").toJavaList(ToolResponseMessage.ToolResponse.class))
                        .metadata(metadata)
                        .build();
            }
            case SYSTEM: {
                return SystemMessage.builder()
                        .text(json.getString("content"))
                        .build();
            }
            default:{
                log.error("unknown message type: {}", type);
                return null;
            }
        }
    }

    private Map<String, Object> parseMetadata(JSONObject json) {
        JSONObject metadataJson = json.getJSONObject("metadata");
        return metadataJson == null ? new HashMap<>() : new HashMap<>(metadataJson);
    }

    public List<SimpleMessage> simpleParse(List<Message> messages){
        List<SimpleMessage> resultList = new ArrayList<>();
        for(Message message : messages){
            // 专家原文保留供任务上下文与审计；界面只展示协调器统一回复，避免恢复后重复显示。
            if (Boolean.TRUE.equals(message.getMetadata().get(com.fancy.taxiagent.agentbase.task.TaskMessages.INTERNAL_CHILD))) continue;
            switch (message.getMessageType()){
                case USER -> resultList.add(SimpleMessage.user(message));
                case ASSISTANT -> resultList.add(SimpleMessage.assistant(message));
                case TOOL -> {
                    // 界面恢复展示用户反馈原话，专家历史仍保留原 TOOL 响应与调用配对。
                    if (Boolean.TRUE.equals(message.getMetadata().get("userFeedback"))
                            && !message.getMetadata().containsKey(com.fancy.taxiagent.agentbase.task.TaskMessages.SOURCE_MESSAGE)) {
                        for (var response : ((ToolResponseMessage) message).getResponses()) {
                            if ("notifyUser".equals(response.name())) resultList.add(SimpleMessage.user(UserMessage.builder()
                                    .text(response.responseData()).metadata(message.getMetadata()).build()));
                        }
                    }
                }
            }
        }
        return resultList;
    }
}
