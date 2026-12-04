/** 工具回查回归测试：验证注册名称、会话隔离以及确认反馈的序列化保真。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.MessageParser;
import com.fancy.taxiagent.agentbase.memory.ToolResponseMemory;
import com.fancy.taxiagent.agentbase.tool.ToolRepPointerTool;
import com.fancy.taxiagent.mapper.ChatToolResponseMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ContextMemoryToolRecallTest {
    /** 工具暴露的名称应与 Agent 分发及提示词使用的名称相同。 */
    @Test
    void callbackUsesPublicRecallName() {
        var properties = ContextMemoryFixtures.properties();
        var tool = new ToolRepPointerTool(mock(ToolResponseMemory.class), properties,
                new com.fancy.taxiagent.agentbase.memory.ContextTokenBudget(properties));
        assertThat(ToolCallbacks.from(tool)).extracting(c -> c.getToolDefinition().name())
                .containsExactly("getToolResponse");
    }

    /** 同一调用 ID 在另一个会话中不可回查。 */
    @SuppressWarnings("unchecked")
    @Test
    void resultCacheIsScopedToConversation() {
        var redis = mock(StringRedisTemplate.class);
        var values = (ValueOperations<String, String>) mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var mapper = mock(ChatToolResponseMapper.class);
        var memory = new ToolResponseMemory(redis, mapper, ContextMemoryFixtures.properties(),
                mock(com.fancy.taxiagent.agentbase.task.ChatTaskStore.class));
        memory.save("call_1", ContextMemoryFixtures.task("chat_a"), "仅属于会话A");
        assertThat(memory.get("call_1", ContextMemoryFixtures.task("chat_a"))).isEqualTo("仅属于会话A");
        assertThat(memory.get("call_1", ContextMemoryFixtures.task("chat_b"))).isNull();
    }

    /** 确认页的修改反馈必须原样保存，不能只留下 callId。 */
    @Test
    void confirmationFeedbackSurvivesSerialization() {
        var message = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("confirm_1", "notifyUser", "改去南门，这次选专车")))
                .metadata(Map.of("userFeedback", true, com.fancy.taxiagent.agentbase.task.TaskMessages.TASK_ID, "order1",
                        com.fancy.taxiagent.agentbase.task.TaskMessages.INTENT, "ORDER")).build();
        var parser = new MessageParser();
        var restored = (ToolResponseMessage) parser.unparse(parser.parse(message));
        assertThat(restored.getResponses().getFirst().responseData()).isEqualTo("改去南门，这次选专车");
        assertThat(restored.getMetadata()).containsEntry("userFeedback", true);
        assertThat(parser.simpleParse(List.of(restored))).singleElement().satisfies(display -> {
            assertThat(display.getRole()).isEqualTo("USER");
            assertThat(display.getContent()).isEqualTo("改去南门，这次选专车");
            assertThat(display.getTaskId()).isEqualTo("order1");
            assertThat(display.getIntent()).isEqualTo("ORDER");
        });
    }
}
