/*
 * 通用对话 Agent：结合 MessageMemory 保存会话，通过 OpenAI 兼容客户端生成流式文本回复。
 */
package com.fancy.taxiagent.agents;

import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ContextBuilder;
import com.fancy.taxiagent.agentbase.memory.ContextLimitException;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import com.fancy.taxiagent.agentbase.execution.AgentRun;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.fancy.taxiagent.config.ChatProperties.OTHER_CLIENT_SYS_PROMPT;

@Service
@Slf4j
@RequiredArgsConstructor
public class FallbackAgent {
    private final ChatModel openAiChatModel;
    private final MessageMemory messageMemory;
    private final ContextBuilder contextBuilder;


    /** 加载会话历史，生成流式文本回复并保存新增消息。 */
    public void invoke(AgentRun run, String chatId, String userId, String userMessage) {
        log.info("[OtherAgent] invoke: chatId={}, userId={}", chatId, userId);
        run.checkActive();
        contextBuilder.validateUserInput(userMessage);

        // 获取历史消息
        List<Message> history = new ArrayList<>(contextBuilder.loadHistory(run.task()));
        int originalHistorySize = history.size();

        // 用户消息
        if (!run.hasSharedInput()) {
            history.add(new UserMessage(userMessage));
            run.checkpoint(history, originalHistorySize, messageMemory);
        }

        if (run.yieldIfQueued()) return;
        List<Message> modelHistory;
        try {
            modelHistory = contextBuilder.build(OTHER_CLIENT_SYS_PROMPT, run.task(), run.assignment(), history, List.of());
        } catch (ContextLimitException e) {
            run.checkpoint(history, originalHistorySize, messageMemory);
            AgentStreamSupport.fail(run, e);
            return;
        }
        Prompt prompt = new Prompt(modelHistory, OpenAiChatOptions.builder()
                .model(contextBuilder.model())
                .maxTokens(contextBuilder.responseReserveTokens())
                .streamUsage(true)
                .topP(0.7)
                .temperature(0.7)
                .internalToolExecutionEnabled(false)
                .build());

        StringBuilder contentBuffer = new StringBuilder();
        AtomicReference<AssistantMessage> assistantMessageRef = new AtomicReference<>();

        run.reserveModel(contextBuilder.estimate(prompt), contextBuilder.responseReserveTokens());
        run.subscribe(this.openAiChatModel.stream(prompt).publishOn(Schedulers.boundedElastic()),
                        chatResponse -> {
                            contextBuilder.recordUsage(chatResponse, prompt);
                            Generation generation = chatResponse.getResult();
                            if (generation == null) {
                                return;
                            }

                            AssistantMessage msg = generation.getOutput();
                            String content = msg == null ? null : msg.getText();
                            if (content != null && !content.isEmpty()) {
                                run.emit(AgentEvent.message(content));
                                contentBuffer.append(content);
                            }
                            assistantMessageRef.set(msg);
                        },
                        () -> {
                            try {
                                AssistantMessage finalMsg = assistantMessageRef.get();
                                if (finalMsg == null) {
                                    run.checkpoint(history, originalHistorySize, messageMemory);
                                    run.complete();
                                    return;
                                }

                                AssistantMessage build = AssistantMessage.builder()
                                        .content(contentBuffer.toString())
                                        .properties(finalMsg.getMetadata())
                                        .toolCalls(finalMsg.getToolCalls())
                                        .build();
                                history.add(build);

                                run.checkpoint(history, originalHistorySize, messageMemory);
                                run.complete();
                            } catch (RuntimeException e) {
                                AgentStreamSupport.fail(run, e);
                            }
                        });
    }


}
