/** 对话边界测试：验证读取前归属校验、分类前输入拒绝、异步异常结束以及写参数类型限制。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.chatinfo.ChatManager;
import com.fancy.taxiagent.agents.*;
import com.fancy.taxiagent.controller.ChatController;
import com.fancy.taxiagent.domain.dto.*;
import com.fancy.taxiagent.mapper.ChatMessageMapper;
import com.fancy.taxiagent.security.*;
import com.fancy.taxiagent.service.ChatService;
import com.fancy.taxiagent.service.impl.ChatServiceImpl;
import com.fancy.taxiagent.service.base.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Sinks;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryBoundaryTest {
    /** 外部 chatId 不足以取得摘要；新会话可初始化，存在会话必须属于当前用户。 */
    @Test
    void ownershipIsVerifiedBeforeSnapshotAndHistoryRead() {
        var mapper = mock(ChatMessageMapper.class);
        var mysql = new MysqlMemory(mapper, new MessageParser(), mock(ContextSnapshotStore.class),
                mock(ApplicationEventPublisher.class), mock(PreferenceStore.class));
        when(mapper.owners("chat")).thenReturn(List.of("2"));
        assertThatThrownBy(() -> mysql.requireAccess("1", "chat", true)).isInstanceOf(IllegalArgumentException.class);
        when(mapper.owners("new_chat")).thenReturn(List.of());
        assertThatCode(() -> mysql.requireAccess("1", "new_chat", true)).doesNotThrowAnyException();
        assertThatThrownBy(() -> mysql.requireOwner("1", "new_chat")).isInstanceOf(IllegalArgumentException.class);
        var memory = mock(MessageMemory.class);
        doThrow(new IllegalArgumentException("无权读取")).when(memory).requireOwner("1", "chat");
        var context = ContextMemoryFixtures.builder(memory, ContextMemoryFixtures.properties());
        assertThatThrownBy(() -> context.loadHistory(ContextMemoryFixtures.task("chat"))).isInstanceOf(IllegalArgumentException.class);
        verify(memory, never()).getPageAfter(anyString(), anyString(), anyLong(), anyInt());
    }

    /** 长度限制在分类缓存和模型之前执行，不能先付费分类再发现外部输入无效。 */
    @Test
    void invalidInputStopsBeforeRoutingModel() {
        var properties = ContextMemoryFixtures.properties();
        properties.setUserMessageMaxChars(256);
        var memory = mock(MessageMemory.class);
        var context = ContextMemoryFixtures.builder(memory, properties);
        var model = mock(ChatModel.class);
        var service = new ChatServiceImpl(memory, context,
                mock(OrderAgent.class), mock(FallbackAgent.class), mock(DailyAgent.class), mock(SupportAgent.class),
                mock(ChatManager.class), mock(ClassificationCache.class),
                mock(com.fancy.taxiagent.agentbase.task.ChatTaskStore.class), new ObjectMapper(), mock(TaskCoordinator.class), model);
        var input = new ChatParamDTO();
        input.setPrompt("长".repeat(300));
        assertThatThrownBy(() -> service.chat("chat", input, new ContextMemoryAgentRun(Sinks.many().unicast().onBackpressureBuffer(), "1", "chat"), "1", com.fancy.taxiagent.agentbase.execution.ChatMailboxStore.Kind.CHAT))
                .isInstanceOf(ContextLimitException.class);
        verify(model, never()).call(any(Prompt.class));
        verify(memory, never()).get(anyString(), anyString(), anyInt());
    }

    /** CompletableFuture 中的读取/压缩异常必须进入既有 error 事件并关闭 Flux。 */
    @Test
    void asyncControllerFailureEndsStreamWithoutRawExceptionLeak() {
        var controller = new ChatController();
        var service = mock(com.fancy.taxiagent.service.base.ChatMailbox.class);
        ReflectionTestUtils.setField(controller, "mailbox", service);
        doThrow(new IllegalStateException("不应外泄的内部详情")).when(service)
                .submit(anyString(), anyString(), any(), any());
        UserTokenContext.set(UserToken.builder().userId(1L).role("USER").build());
        try {
            List<AgentEvent> events = controller.chat("chat", new ChatParamDTO()).collectList()
                    .block(Duration.ofSeconds(5));
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo("error");
                assertThat(event.payload().toString()).doesNotContain("内部详情");
            });
        } finally {
            UserTokenContext.clear();
        }
    }

    /** 空参数对象可以写，数组和过长参数不能执行任何写工具。 */
    @Test
    void writeToolArgumentsMustBeObjectsAndWithinLengthLimit() {
        var properties = ContextMemoryFixtures.properties();
        var cache = new ToolCallCache(properties, new ObjectMapper(), Clock.systemUTC());
        AtomicInteger writes = new AtomicInteger();
        cache.execute("createOrder", "[]", "array", () -> "写入" + writes.incrementAndGet());
        cache.execute("createOrder", "x".repeat(properties.getToolArgumentMaxChars() + 1), "large",
                () -> "写入" + writes.incrementAndGet());
        assertThat(writes.get()).isZero();
        cache.execute("createOrder", "{}", "valid", () -> "写入" + writes.incrementAndGet());
        assertThat(writes.get()).isEqualTo(1);
    }
}
