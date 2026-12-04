/** 真实 Agent 与邮箱接入测试：核对安全边界的新输入让出、工具配对和确认恢复，不使用真实模型或订单。 */
package com.fancy.taxiagent.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.tool.*;
import com.fancy.taxiagent.agents.DailyAgent;
import com.fancy.taxiagent.agents.OrderAgent;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.config.ChatMailboxProperties;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.dto.ChatParamDTO;
import com.fancy.taxiagent.service.ChatService;
import com.fancy.taxiagent.service.base.ChatMailbox;
import com.fancy.taxiagent.service.base.ChatRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.publisher.Flux;

import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatMailboxAgentTest {
    /** 模型等待期间收到修改，旧参数工具不得继续派发，后续请求能看到原文及已配对的历史。 */
    @Test
    void correctionDuringModelRequestSkipsOldToolAndContinuesFromCheckpoint() throws Exception {
        try (Harness harness = new Harness()) {
            GeoRegeoTool geo = mock(GeoRegeoTool.class);
            ToolRepPointerTool pointer = mock(ToolRepPointerTool.class);
            DailyAgent agent = new DailyAgent(harness.model, harness.memory, harness.context, new ObjectMapper(),
                    mock(CurWeatherTool.class), geo, mock(POISearchTool.class), mock(UserPOITool.class),
                    mock(DailyTool.class), pointer, mock(POIAroundTool.class));
            doAnswer(invocation -> { harness.bind(invocation.getArgument(2), invocation.getArgument(1), ChatIntent.DAILY);
                agent.invoke(invocation.getArgument(2), invocation.getArgument(0),
                    invocation.getArgument(3), invocation.<ChatParamDTO>getArgument(1).getPrompt()); return null; })
                    .when(harness.chats).chat(anyString(), any(), any(), anyString(), any());
            AtomicInteger requests = new AtomicInteger();
            CountDownLatch correctionSubmitted = new CountDownLatch(1);
            when(harness.model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                return switch (requests.incrementAndGet()) {
                    case 1 -> {
                        harness.mailbox.enqueue("1", "chat", new ChatParamDTO("起点改为北门", "new", null, null, null), ChatMailboxStore.Kind.CHAT);
                        correctionSubmitted.countDown();
                        yield tool("old_geo", "geo", "{\"address\":\"南门\",\"city\":\"北京\"}");
                    }
                    case 2 -> tool("new_geo", "geo", "{\"address\":\"北门\",\"city\":\"北京\"}");
                    default -> text("已按北门更新");
                };
            });
            when(geo.geo(anyString(), anyString(), any())).thenReturn("北门真实查询结果");
            harness.mailbox.enqueue("1", "chat", new ChatParamDTO("查询南门", "old", null, null, null), ChatMailboxStore.Kind.CHAT);
            assertThat(correctionSubmitted.await(5, TimeUnit.SECONDS)).isTrue();
            List<AgentEvent> result = harness.mailbox.observe("1", "new", 0).collectList().block(Duration.ofSeconds(10));
            assertThat(result).filteredOn(event -> event.type().equals("message")).extracting(AgentEvent::payload).contains("已按北门更新");
            verify(geo, never()).geo(eq("南门"), anyString(), any());
            verify(geo).geo(eq("北门"), eq("北京"), any());
            assertThat(harness.store.find("1", "old").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.YIELDED);
            assertThat(harness.history).filteredOn(UserMessage.class::isInstance).extracting(Message::getText)
                    .containsExactly("查询南门", "起点改为北门");
            assertPaired(harness.history);
        }
    }

    /** 真正的确认暂停后才释放执行权，恢复反馈只保存一次，重复确认不产生第二个订单调用。 */
    @SuppressWarnings("unchecked")
    @Test
    void orderConfirmationAndResumeUseSameMailboxWithoutDuplicateCreation() {
        try (Harness harness = new Harness()) {
            harness.store.database.quote("1", "chat", "prepare_quote");
            OrderTool orders = mock(OrderTool.class);
            when(orders.notifyUser(any())).thenReturn("");
            when(orders.markOrderReadyForCreate(any())).thenReturn("已准备创建");
            when(orders.createOrder(any())).thenReturn("创建结果 order-1");
            OrderAgent agent = new OrderAgent(harness.model, harness.memory, harness.context, harness.store.tasks, new ObjectMapper(),
                    orders, mock(POISearchTool.class), mock(ToolRepPointerTool.class), mock(TrafficTool.class),
                    mock(UserPOISearchTool.class), mock(GeoRegeoTool.class));
            doAnswer(invocation -> { harness.bind(invocation.getArgument(2), invocation.getArgument(1), ChatIntent.ORDER);
                agent.invoke(invocation.getArgument(2), invocation.getArgument(0), invocation.getArgument(3),
                    invocation.<ChatParamDTO>getArgument(1).getPrompt()); return null; })
                    .when(harness.chats).chat(anyString(), any(), any(), anyString(), any());
            doAnswer(invocation -> { harness.bind(invocation.getArgument(2), invocation.getArgument(1), ChatIntent.ORDER);
                agent.resume(invocation.getArgument(2), invocation.getArgument(0), invocation.getArgument(3),
                    invocation.<ChatParamDTO>getArgument(1).getPrompt()); return null; })
                    .when(harness.chats).resume(anyString(), any(), any(), anyString());
            when(harness.model.stream(any(Prompt.class))).thenReturn(tool("notify", "notifyUser", "{}"),
                    Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(List.of(
                            new AssistantMessage.ToolCall("ready", "function", "markOrderReadyForCreate", "{}"),
                            new AssistantMessage.ToolCall("create", "function", "createOrder", "{}"))).build())))),
                    text("订单已创建"));
            harness.mailbox.enqueue("1", "chat", new ChatParamDTO("叫车", "quote", null, null, null), ChatMailboxStore.Kind.CHAT);
            var confirmation = harness.mailbox.observe("1", "quote", 0).collectList().block(Duration.ofSeconds(10));
            assertThat(confirmation).filteredOn(event -> event.type().equals("confirm")).hasSize(1);
            assertThat(harness.store.find("1", "quote").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.WAITING_CONFIRMATION);
            harness.mailbox.enqueue("1", "chat", new ChatParamDTO("确认", "accept", "quote", null, null), ChatMailboxStore.Kind.RESUME);
            harness.mailbox.observe("1", "accept", 0).collectList().block(Duration.ofSeconds(10));
            assertThatThrownBy(() -> harness.mailbox.enqueue("1", "chat", new ChatParamDTO("确认", "duplicate", "quote", null, null), ChatMailboxStore.Kind.RESUME))
                    .isInstanceOf(MailboxException.class);
            verify(orders).createOrder(any());
            assertThat(harness.history).filteredOn(ToolResponseMessage.class::isInstance)
                    .flatExtracting(message -> ((ToolResponseMessage) message).getResponses())
                    .filteredOn(response -> response.name().equals("notifyUser"))
                    .extracting(ToolResponseMessage.ToolResponse::responseData).containsExactly("确认");
            assertPaired(harness.history);
        }
    }

    /** 每个声明的工具调用都有同 ID 响应，批次检查点与最终保存不重复追加。 */
    private void assertPaired(List<Message> history) {
        List<String> calls = history.stream().filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                .flatMap(message -> message.getToolCalls().stream()).map(AssistantMessage.ToolCall::id).toList();
        List<String> results = history.stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream()).map(ToolResponseMessage.ToolResponse::id).toList();
        assertThat(results).containsExactlyElementsOf(calls);
    }

    private Flux<ChatResponse> tool(String id, String name, String arguments) {
        return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build()))));
    }
    private Flux<ChatResponse> text(String text) { return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(text))))); }

    /** 保留真实 Agent 和运行控制，模型、业务工具及外部存储提供可控的反馈。 */
    private static final class Harness implements AutoCloseable {
        final ChatMailboxTestStore store = new ChatMailboxTestStore();
        final ChatService chats = mock(ChatService.class);
        final ContextBuilder context = mock(ContextBuilder.class);
        final MessageMemory memory = mock(MessageMemory.class);
        final ChatModel model = mock(ChatModel.class);
        final List<Message> history = new CopyOnWriteArrayList<>();
        final ScheduledExecutorService schedule = Executors.newScheduledThreadPool(2);
        final ExecutorService worker = Executors.newFixedThreadPool(2);
        final ChatMailbox mailbox;
        Harness() {
            ChatMailboxProperties properties = new ChatMailboxProperties(); properties.setPollMillis(50);
            ChatRateLimiter limiter = mock(ChatRateLimiter.class); when(limiter.tryAcquire(anyString())).thenReturn(true);
            when(context.loadHistory(any(TaskContext.class))).thenAnswer(invocation ->
                    new ArrayList<>(store.tasks.page(invocation.getArgument(0), 0, 256)));
            when(context.build(anyString(), any(TaskContext.class), nullable(TaskAssignment.class), anyList(), anyList()))
                    .thenAnswer(invocation -> new ArrayList<>(invocation.<List<Message>>getArgument(3)));
            when(context.model()).thenReturn("test-model"); when(context.responseReserveTokens()).thenReturn(256);
            when(context.newToolCache()).thenAnswer(invocation -> new ToolCallCache(new ChatContextProperties(), new ObjectMapper(), Clock.systemUTC()));
            when(context.toolResult(anyString(), anyString(), any(ToolCallCache.Result.class))).thenAnswer(invocation -> invocation.<ToolCallCache.Result>getArgument(2).data());
            when(memory.save(anyString(), anyString(), anyList())).thenAnswer(invocation -> {
                List<Message> messages = store.database.save(invocation.getArgument(1), invocation.getArgument(2));
                history.addAll(messages); return messages;
            });
            mailbox = new ChatMailbox(store, properties, chats, context, memory, limiter, schedule, worker); mailbox.start();
        }
        void bind(AgentRun run, ChatParamDTO input, ChatIntent intent) {
            run.guarded(() -> {
                TaskContext task = store.tasks.bind("1", "chat", input.getRequestId(), intent,
                        input.getConfirmationId() == null ? intent == ChatIntent.ORDER ? TaskAction.CONTINUE : TaskAction.QUERY
                                : TaskRules.feedbackAction(input.getPrompt()),
                        input.getTaskId(), null, input.getConfirmationId());
                run.bindTask(task);
                return null;
            });
        }
        @Override public void close() { mailbox.close(); schedule.shutdownNow(); worker.shutdownNow(); }
    }
}
