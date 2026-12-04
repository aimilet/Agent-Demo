/** 记忆模型调用：复用现有 ChatModel，禁用工具，独立限制输入、输出、响应长度及等待时间。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.config.ChatContextProperties;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.List;
import java.util.Set;

@Component
@Slf4j
public class MemoryModelClient {
    private final ChatModel model;
    private final ChatContextProperties properties;
    private final ContextTokenBudget budget;

    /** 摘要与偏好复用领域对话的 OpenAI 兼容模型，和 DashScope 分类模型同时存在时也能明确装配。 */
    public MemoryModelClient(@Qualifier("openAiChatModel") ChatModel model, ChatContextProperties properties, ContextTokenBudget budget) {
        this.model = model;
        this.properties = properties;
        this.budget = budget;
    }

    public int inputTokens(String instructions, String data) {
        return budget.estimate(List.of(new SystemMessage(instructions), new UserMessage(data)), List.of());
    }

    /** 流式收集有绝对超时，后台提取不会无限占住工作线程。 */
    public String generate(String instructions, String data, int maxOutputTokens, int maxInputTokens) {
        int inputLimit = Math.min(Math.min(maxInputTokens, properties.getMaxInputTokens()),
                properties.getContextWindowTokens() - maxOutputTokens);
        if (maxOutputTokens <= 0 || inputLimit <= 0 || inputTokens(instructions, data) > inputLimit) {
            throw new ContextLimitException("记忆整理输入超过单批预算，原始历史已保留。");
        }
        Prompt prompt = new Prompt(List.of(new SystemMessage(instructions), new UserMessage(data)),
                OpenAiChatOptions.builder().model(properties.getModel()).temperature(0.1)
                        .maxTokens(maxOutputTokens).streamUsage(true).toolCallbacks(List.of()).toolNames(Set.of())
                        .internalToolExecutionEnabled(false).build());
        String output;
        try {
            output = model.stream(prompt).doOnNext(response -> {
                        var usage = response.getMetadata().getUsage();
                        if (usage != null && usage.getPromptTokens() != null && usage.getPromptTokens() > 0) {
                            log.info("记忆整理模型用量: inputTokens={}, outputTokens={}",
                                    usage.getPromptTokens(), usage.getCompletionTokens());
                        }
                    }).map(response -> response.getResult() == null
                        || response.getResult().getOutput().getText() == null ? ""
                        : response.getResult().getOutput().getText())
                .reduce(new StringBuilder(), (buffer, piece) -> {
                    if ((long) buffer.length() + piece.length() > (long) maxOutputTokens * 16) {
                        throw new ContextLimitException("记忆模型返回内容超过长度限制");
                    }
                    return buffer.append(piece);
                }).map(StringBuilder::toString)
                .block(Duration.ofSeconds(properties.getMemoryModelTimeoutSeconds()));
        } catch (ContextLimitException e) {
            throw e;
        } catch (RuntimeException e) {
            log.warn("记忆模型调用失败或超时: cause={}", e.getClass().getSimpleName());
            throw new ContextLimitException("记忆模型调用失败或超时，原始历史已保留。");
        }
        if (output == null || output.isBlank()) {
            throw new ContextLimitException("记忆模型未返回有效内容，原始历史已保留。");
        }
        return output;
    }
}
