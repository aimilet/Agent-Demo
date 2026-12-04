/** Token 预算：使用已有 JTokkit 保守估算消息、工具参数和工具定义，供构建与压缩共用。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.config.ChatContextProperties;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.tokenizer.JTokkitTokenCountEstimator;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
public class ContextTokenBudget {
    private final ChatContextProperties properties;
    private final JTokkitTokenCountEstimator estimator = new JTokkitTokenCountEstimator();

    public ContextTokenBudget(ChatContextProperties properties) {
        this.properties = properties;
    }

    /** Qwen 与 JTokkit 的分词器不同，安全系数须结合实际 usage 校准。 */
    public int count(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return (int) Math.min(Integer.MAX_VALUE,
                Math.ceil(estimator.estimate(text) * properties.getTokenSafetyFactor()));
    }

    /** 工具消息的 getText 不包含完整响应，必须逐项统计调用和返回。 */
    public int estimate(List<Message> messages, List<ToolCallback> callbacks) {
        long tokens = 16;
        for (Message message : messages) {
            tokens += 24L + count(message.getMessageType().name());
            if (message instanceof ToolResponseMessage response) {
                for (var item : response.getResponses()) {
                    tokens += 16L + count(item.id()) + count(item.name()) + count(item.responseData());
                }
            } else {
                tokens += count(message.getText());
            }
            if (message instanceof AssistantMessage assistant) {
                for (var call : assistant.getToolCalls()) {
                    tokens += 16L + count(call.id()) + count(call.type())
                            + count(call.name()) + count(call.arguments());
                }
            }
        }
        for (ToolCallback callback : callbacks) {
            var definition = callback.getToolDefinition();
            tokens += 32L + count(definition.name()) + count(definition.description())
                    + count(definition.inputSchema());
        }
        return (int) Math.min(tokens, Integer.MAX_VALUE);
    }

    /** 在 Unicode 码点边界查找有界前缀，不把代理对截成非法字符串。 */
    public String prefix(String text, int maxTokens) {
        if (text == null || maxTokens <= 0) {
            return "";
        }
        if (count(text) <= maxTokens) {
            return text;
        }
        int low = 0;
        int high = text.codePointCount(0, text.length());
        while (low < high) {
            int middle = low + (high - low + 1) / 2;
            String candidate = text.substring(0, text.offsetByCodePoints(0, middle));
            if (count(candidate) <= maxTokens) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }
        return text.substring(0, text.offsetByCodePoints(0, low));
    }
}
