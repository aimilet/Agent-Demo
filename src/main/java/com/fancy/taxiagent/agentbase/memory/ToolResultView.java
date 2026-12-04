/** 工具模型视图：统一热缓存、持久化消息和本轮工具返回的有界表示，原文由 ToolResponseMemory 归档。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.config.ChatContextProperties;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

@Component
public class ToolResultView {
    private final ChatContextProperties properties;
    private final ContextTokenBudget budget;
    private final RagResultView rag;

    public ToolResultView(ChatContextProperties properties, ContextTokenBudget budget) {
        this.properties = properties;
        this.budget = budget;
        rag = new RagResultView(properties, budget);
    }

    /** 确认反馈作为用户原话保留；普通短结果直接可用，长结果明确标注预览范围。 */
    public String render(String callId, String toolName, String result) {
        String data = result == null ? "工具未返回内容" : result;
        if ("searchKnowledgeBase".equals(toolName) && data.startsWith("{")) return rag.render(callId, data);
        if ("notifyUser".equals(toolName) || budget.count(data) <= properties.getToolResultMaxTokens()) {
            return data;
        }
        String header = "callId: " + callId + "\n工具结果预览：\n";
        String suffix = "\n[结果已截断，原文共 " + data.codePointCount(0, data.length())
                + " 字符。需要细节时调用 getToolResponse(callId, offset, limit, keyword) 分页回查。]";
        if (budget.count(header + suffix) + 8 >= properties.getToolResultMaxTokens()) {
            suffix = "\n[结果已截断，请分页回查 getToolResponse]";
        }
        int available = properties.getToolResultMaxTokens() - budget.count(header + suffix) - 8;
        return header + budget.prefix(data, available) + suffix;
    }

    /** 每个重复调用仍返回自己的 ID；引用的是本轮已经归档的真实结果。 */
    public String render(String callId, String toolName, ToolCallCache.Result result) {
        return result.reusedFrom() == null ? render(callId, toolName, result.data())
                : "复用本次请求内的只读结果，来源 callId: " + result.reusedFrom()
                + "。需要原文时调用 getToolResponse 分页回查。";
    }

    /** 不改变调用列表及元数据，保证从任一缓存层读取后的表示一致。 */
    public Message normalize(Message message) {
        if (!(message instanceof ToolResponseMessage response)) {
            return message;
        }
        // 用户反馈是受输入长度限制的原话，不能按工具长结果截成预览，否则会丢失本轮修改或确认。
        if (Boolean.TRUE.equals(response.getMetadata().get("userFeedback"))) return response;
        return ToolResponseMessage.builder().metadata(response.getMetadata())
                .responses(response.getResponses().stream().map(item -> new ToolResponseMessage.ToolResponse(
                        item.id(), item.name(), render(item.id(), item.name(), item.responseData()))).toList())
                .build();
    }

    public List<Message> normalize(List<Message> messages) {
        record Key(String name, String content) {}
        Map<Key, String> firstResults = new HashMap<>();
        List<Message> view = new ArrayList<>();
        for (Message message : messages) {
            Message normalized = normalize(message);
            if (normalized instanceof ToolResponseMessage response) {
                List<ToolResponseMessage.ToolResponse> items = new ArrayList<>();
                for (var item : response.getResponses()) {
                    String data = item.responseData();
                    // 仅合并完整且完全相同的只读结果；预览、用户反馈和写操作不参与。
                    if (ToolCallCache.isReadOnly(item.name()) && !data.startsWith("callId: ")
                            && !data.startsWith("复用本次请求")) {
                        String firstId = firstResults.putIfAbsent(new Key(item.name(), data), item.id());
                        if (firstId != null && !firstId.equals(item.id())) {
                            String reference = "本次工具已执行，返回内容与 callId: " + firstId
                                    + " 一致；需要细节时可用 getToolResponse 回查原文。";
                            if (budget.count(reference) + 8 < budget.count(data)) {
                                data = reference;
                            }
                        }
                    }
                    items.add(new ToolResponseMessage.ToolResponse(item.id(), item.name(), data));
                }
                normalized = ToolResponseMessage.builder().metadata(response.getMetadata()).responses(items).build();
            }
            view.add(normalized);
        }
        return List.copyOf(view);
    }
}
