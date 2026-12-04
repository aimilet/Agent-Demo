/** 真实 Spring 装配回归：两个 ChatModel 同时存在时，记忆整理只使用领域对话的 OpenAI 兼容模型。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.ContextTokenBudget;
import com.fancy.taxiagent.agentbase.memory.MemoryModelClient;
import com.fancy.taxiagent.config.ChatContextProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ContextMemoryModelWiringTest {
    /** 保留真实 Spring 注入和记忆调用链，仅替换外部模型返回，避免依赖任何在线服务。 */
    @Test
    void selectsOpenAiModelWithBothProvidersRegistered() {
        var openAiCalls = new AtomicInteger();
        var dashscopeCalls = new AtomicInteger();
        var runner = new ApplicationContextRunner()
                .withBean(ChatContextProperties.class)
                .withBean(ContextTokenBudget.class)
                .withBean("openAiChatModel", ChatModel.class, () -> model(openAiCalls, "整理完成"))
                .withBean("dashScopeChatModel", ChatModel.class, () -> model(dashscopeCalls, "分类结果"))
                .withUserConfiguration(MemoryModelClient.class);
        runner.run(context -> {
            assertThat(context.getStartupFailure()).isNull();
            assertThat(context.getBean(MemoryModelClient.class).generate("整理已完成记录", "测试原文", 256, 2048))
                    .isEqualTo("整理完成");
            assertThat(openAiCalls.get()).isEqualTo(1);
            assertThat(dashscopeCalls.get()).isZero();
        });
    }

    /** 确定性模型同时实现调用与流式接口，测试只核对供应商选择。 */
    private ChatModel model(AtomicInteger calls, String reply) {
        return new ChatModel() {
            @Override
            public ChatResponse call(Prompt prompt) {
                return new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
            }

            @Override
            public Flux<ChatResponse> stream(Prompt prompt) {
                calls.incrementAndGet();
                return Flux.just(call(prompt));
            }
        };
    }
}
