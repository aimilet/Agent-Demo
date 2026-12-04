/** 邮箱行为测试：使用真实调度器和运行控制，仅替换外部数据库、路由模型与业务依赖。 */
package com.fancy.taxiagent.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.ContextBuilder;
import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ToolCallCache;
import com.fancy.taxiagent.config.ChatMailboxProperties;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.dto.ChatParamDTO;
import com.fancy.taxiagent.service.ChatService;
import com.fancy.taxiagent.service.base.ChatMailbox;
import com.fancy.taxiagent.service.base.ChatRateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatMailboxTest {
    /** 同一会话不能因为路由方法已返回就在第二个实例上开始下一条消息。 */
    @Test
    void sameSessionWaitsForRealCompletionAcrossTwoInstances() {
        try (World world = new World()) {
            ChatMailbox first = world.node();
            ChatMailbox second = world.node();
            first.enqueue("1", "chat", input("first", "r1"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 1);
            second.enqueue("1", "chat", input("second", "r2"), ChatMailboxStore.Kind.CHAT);
            second.tick();
            assertThat(world.runs).hasSize(1);
            assertThat(world.store.find("1", "r2").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.QUEUED);
            world.runs.getFirst().complete();
            await(() -> world.runs.size() == 2);
            assertThat(world.inputs).containsExactly("first", "second");
        }
    }

    /** 不同会话并行启动，不会因某个会话等待模型而共享一把全局执行锁。 */
    @Test
    void independentSessionsRunWhileFirstSessionIsStillActive() {
        try (World world = new World()) {
            ChatMailbox first = world.node();
            ChatMailbox second = world.node();
            first.enqueue("1", "chat_a", input("a", "ra"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 1);
            second.enqueue("2", "chat_b", input("b", "rb"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 2);
            assertThat(world.store.find("1", "ra").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.RUNNING);
            assertThat(world.store.find("2", "rb").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.RUNNING);
        }
    }

    /** 相同请求身份可以重连，内容不同则拒绝，去重不再调用模型或重复计入入队限流。 */
    @Test
    void duplicateRequestDoesNotRestartAndCannotChangePayload() {
        try (World world = new World()) {
            ChatMailbox first = world.node();
            ChatMailbox second = world.node();
            first.enqueue("1", "chat", input("hello", "same"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 1);
            second.enqueue("1", "chat", input("hello", "same"), ChatMailboxStore.Kind.CHAT);
            assertThatThrownBy(() -> second.enqueue("1", "chat", input("changed", "same"), ChatMailboxStore.Kind.CHAT))
                    .isInstanceOf(MailboxException.class);
            verify(world.limiter).tryAcquire("1");
            assertThat(world.runs).hasSize(1);
        }
    }

    /** 队列满时拒绝新消息，已接受的请求留在共享存储中等待真实完成。 */
    @Test
    void pendingCapacityIsEnforcedWithoutDroppingAcceptedMessage() {
        try (World world = new World()) {
            world.properties.setPendingPerChat(1);
            ChatMailbox mailbox = world.node();
            mailbox.enqueue("1", "chat", input("active", "active"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 1);
            mailbox.enqueue("1", "chat", input("queued", "queued"), ChatMailboxStore.Kind.CHAT);
            assertThatThrownBy(() -> mailbox.enqueue("1", "chat", input("overflow", "overflow"), ChatMailboxStore.Kind.CHAT))
                    .isInstanceOf(MailboxException.class);
            assertThat(world.store.find("1", "queued").orElseThrow().command().prompt()).isEqualTo("queued");
            assertThat(world.store.find("1", "overflow")).isEmpty();
        }
    }

    /** 断开事件订阅后工作继续保存，另一个实例能够分页读到结果而不重启执行。 */
    @Test
    void disconnectedObserverCanReplayPersistedResultOnAnotherInstance() {
        try (World world = new World()) {
            ChatMailbox first = world.node();
            ChatMailbox second = world.node();
            first.enqueue("1", "chat", input("hello", "replay"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 1);
            var observer = first.observe("1", "replay", 0).subscribe();
            observer.dispose();
            world.runs.getFirst().emit(AgentEvent.message("断连之后保存的真实结果"));
            world.runs.getFirst().complete();
            List<AgentEvent> replay = second.observe("1", "replay", 0).collectList().block(Duration.ofSeconds(5));
            assertThat(replay).filteredOn(event -> event.type().equals("message"))
                    .extracting(AgentEvent::payload).containsExactly("断连之后保存的真实结果");
            assertThat(world.runs).hasSize(1);
        }
    }

    /** 读取和取消请求都检查用户，不能仅凭猜到请求 ID 读取别人的输出。 */
    @Test
    void foreignUserCannotReadOrCancelRequest() {
        try (World world = new World()) {
            ChatMailbox mailbox = world.node();
            mailbox.enqueue("1", "chat", input("private", "private"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 1);
            assertThatThrownBy(() -> mailbox.cancel("2", "private")).isInstanceOf(MailboxException.class);
            var events = mailbox.observe("2", "private", 0).collectList().block(Duration.ofSeconds(5));
            assertThat(events).singleElement().satisfies(event -> {
                assertThat(event.type()).isEqualTo("error");
                assertThat(event.payload().toString()).doesNotContain("private");
            });
            assertThat(world.store.find("1", "private").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.RUNNING);
        }
    }

    /** 排队取消不运行；活动取消会释放订阅，而不是仅停止某个 HTTP 输出流。 */
    @Test
    void queuedCancellationSkipsExecutionAndActiveCancellationStopsSubscription() {
        try (World world = new World()) {
            ChatMailbox mailbox = world.node();
            mailbox.enqueue("1", "chat", input("active", "active"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 1);
            mailbox.enqueue("1", "chat", input("queued", "queued"), ChatMailboxStore.Kind.CHAT);
            mailbox.cancel("1", "queued");
            AtomicBoolean disposed = new AtomicBoolean();
            Sinks.Many<ChatResponse> model = Sinks.many().unicast().onBackpressureBuffer();
            world.runs.getFirst().subscribe(model.asFlux().doOnCancel(() -> disposed.set(true)), response -> {}, () -> {});
            mailbox.cancel("1", "active");
            await(disposed::get);
            assertThat(world.store.find("1", "queued").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.CANCELLED);
            assertThat(world.store.find("1", "active").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.INTERRUPTED);
            assertThat(world.runs).hasSize(1);
        }
    }

    /** 领取新代次之后，旧实例不能追加事件或提交业务检查点。 */
    @Test
    void staleRunCannotPublishOrMutateAfterTakeover() {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        var first = claim(store, "chat", "r1", "old");
        var run = new MailboxAgentRun(store, first, new ChatMailboxProperties());
        store.enqueue(new ChatMailboxStore.Command("r2", "chat", "1", "next", ChatMailboxStore.Kind.CHAT, null, null, null), 32);
        store.advance(Duration.ofSeconds(31));
        var next = store.claim("chat", "new", 30, 600).orElseThrow();
        AtomicInteger writes = new AtomicInteger();
        assertThat(next.epoch()).isGreaterThan(first.epoch());
        assertThatThrownBy(() -> run.guarded(writes::incrementAndGet)).isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> run.emit(AgentEvent.notify("迟到事件"))).isInstanceOf(MailboxException.class);
        assertThat(writes).hasValue(0);
        assertThat(store.page("1", "r1", 0, 64).events()).noneSatisfy(event -> assertThat(event.value().payload()).isEqualTo("迟到事件"));
    }

    /** 未返回的写工具阻止另一实例接管；原执行者真正返回并保存配对结果后才能解除隔离。 */
    @Test
    void inFlightWriteDoesNotOverlapWithTakeoverAndKeepsCompletedFacts() throws Exception {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        var claim = claim(store, "chat", "r1", "old");
        var run = new MailboxAgentRun(store, claim, new ChatMailboxProperties());
        MessageMemory memory = mock(MessageMemory.class);
        when(memory.save(anyString(), anyString(), anyList())).thenAnswer(invocation -> invocation.getArgument(2));
        var call = new AssistantMessage.ToolCall("write", "function", "createOrder", "{}");
        List<Message> history = new ArrayList<>(List.of(new UserMessage("创建订单"), AssistantMessage.builder().content("").toolCalls(List.of(call)).build()));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> executing = worker.submit(() -> run.critical(history, 0, memory, () -> {
                var result = run.tool(call, () -> {
                    writes.incrementAndGet(); entered.countDown(); waitFor(release);
                    return new ToolCallCache.Result("订单结果已保存", null);
                });
                history.add(ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), result.data()))).build());
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            store.enqueue(new ChatMailboxStore.Command("r2", "chat", "1", "next", ChatMailboxStore.Kind.CHAT, null, null, null), 32);
            store.advance(Duration.ofSeconds(31));
            assertThat(store.claim("chat", "new", 30, 600)).isEmpty();
            assertThat(store.blocked("chat")).isTrue();
            release.countDown(); executing.get(5, TimeUnit.SECONDS);
            assertThat(writes).hasValue(1);
            assertThat(store.blocked("chat")).isFalse();
            assertThat(store.find("1", "r2").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            verify(memory).save(eq("1"), eq("chat"), argThat(messages -> messages.stream().anyMatch(ToolResponseMessage.class::isInstance)));
        } finally { release.countDown(); worker.shutdownNow(); }
    }

    /** 写工具错误不证明没有副作用，不能继续运行下一调用或自动重放原请求。 */
    @Test
    void uncertainWriteFailureQuarantinesSessionAndStopsNextTool() {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        var run = new MailboxAgentRun(store, claim(store, "chat", "r1", "worker"), new ChatMailboxProperties());
        MessageMemory memory = mock(MessageMemory.class);
        when(memory.save(anyString(), anyString(), anyList())).thenAnswer(invocation -> invocation.getArgument(2));
        var first = new AssistantMessage.ToolCall("one", "function", "createOrder", "{}");
        var second = new AssistantMessage.ToolCall("two", "function", "createOrder", "{}");
        List<Message> history = new ArrayList<>(List.of(new UserMessage("创建"), AssistantMessage.builder().content("").toolCalls(List.of(first, second)).build()));
        AtomicInteger later = new AtomicInteger();
        assertThatThrownBy(() -> run.critical(history, 0, memory, () -> {
            run.tool(first, () -> new ToolCallCache.Result("工具执行失败: 网络结果未知", null));
            run.tool(second, () -> new ToolCallCache.Result("第二次写入" + later.incrementAndGet(), null));
        })).isInstanceOf(MailboxException.class);
        assertThat(later).hasValue(0);
        assertThat(store.blocked("chat")).isTrue();
        assertThat(run.completion()).isCompletedWithValue(ChatMailboxStore.Status.FAILED);
        assertThat(history.getLast()).isInstanceOf(ToolResponseMessage.class);
    }

    /** 确认版本只能消费一次，不同请求 ID 也不能重复确认已经接续的报价。 */
    @Test
    void confirmationIsBoundToCurrentPauseAndConsumedOnce() {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        var run = new MailboxAgentRun(store, claim(store, "chat", "quote", "worker"), new ChatMailboxProperties());
        var task = store.database.quote("1", "chat", "quote");
        run.bindTask(task);
        assertThat(run.pauseForConfirmation(AgentEvent.comfirm("报价"),
                () -> store.tasks.publishConfirmation(task, "quote", "notify"))).isTrue();
        assertThatThrownBy(() -> store.enqueue(new ChatMailboxStore.Command("bad", "chat", "1", "确认", ChatMailboxStore.Kind.RESUME, null, null, null), 32))
                .isInstanceOf(MailboxException.class);
        store.enqueue(new ChatMailboxStore.Command("accept", "chat", "1", "确认", ChatMailboxStore.Kind.RESUME, "quote", null, null), 32);
        var resumed = store.claim("chat", "worker", 30, 600).orElseThrow();
        var second = new MailboxAgentRun(store, resumed, new ChatMailboxProperties());
        var feedback = store.tasks.bind("1", "chat", "accept", com.fancy.taxiagent.agentbase.task.ChatIntent.ORDER,
                com.fancy.taxiagent.agentbase.task.TaskAction.CONFIRM, task.taskId(), null, "quote");
        second.bindTask(feedback);
        second.guarded(() -> { store.tasks.acceptFeedback(feedback, "确认"); second.consumeConfirmation(); return null; });
        second.complete();
        assertThatThrownBy(() -> store.enqueue(new ChatMailboxStore.Command("duplicate", "chat", "1", "确认", ChatMailboxStore.Kind.RESUME, "quote", null, null), 32))
                .isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> store.enqueue(new ChatMailboxStore.Command("late", "chat", "1", "确认", ChatMailboxStore.Kind.RESUME, "quote", null, null), 32))
                .isInstanceOf(MailboxException.class);
    }

    /** 确认发布与新消息入队竞争时，新消息优先，不能发出马上失效的旧确认。 */
    @Test
    void queuedCorrectionPreventsPublishingStaleConfirmation() {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        var run = new MailboxAgentRun(store, claim(store, "chat", "quote", "worker"), new ChatMailboxProperties());
        store.enqueue(new ChatMailboxStore.Command("change", "chat", "1", "更改起点", ChatMailboxStore.Kind.CHAT, null, null, null), 32);
        AtomicBoolean changedWaitingState = new AtomicBoolean();
        assertThat(run.pauseForConfirmation(AgentEvent.comfirm("旧报价"), () -> changedWaitingState.set(true))).isFalse();
        assertThat(changedWaitingState).isFalse();
        assertThat(run.yieldIfQueued()).isTrue();
        assertThat(store.find("1", "quote").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.YIELDED);
    }

    /** API 参数不接受数字或对象自动转换，也不允许非法身份进入存储层。 */
    @Test
    void jsonTypesAndIdentityBoundariesAreChecked() throws Exception {
        ObjectMapper json = new ObjectMapper();
        assertThatThrownBy(() -> json.readValue("{\"prompt\":123}", ChatParamDTO.class)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> json.readValue("{\"prompt\":\"ok\",\"requestId\":{}}", ChatParamDTO.class)).isInstanceOf(Exception.class);
        assertThat(json.readValue("{\"prompt\":\"ok\",\"requestId\":\"r\"}", ChatParamDTO.class).getPrompt()).isEqualTo("ok");
        try (World world = new World()) {
            ChatMailbox mailbox = world.node();
            assertThatThrownBy(() -> mailbox.enqueue("9223372036854775808", "chat", input("ok", "r"), ChatMailboxStore.Kind.CHAT)).isInstanceOf(MailboxException.class);
            assertThatThrownBy(() -> mailbox.enqueue("1", "../chat", input("ok", "r"), ChatMailboxStore.Kind.CHAT)).isInstanceOf(MailboxException.class);
            assertThatThrownBy(() -> mailbox.enqueue("1", "chat", input("ok", "bad id"), ChatMailboxStore.Kind.CHAT)).isInstanceOf(MailboxException.class);
            assertThat(world.runs).isEmpty();
        }
    }

    /** 超出保存额度时明确失败，不能以正常完成掩盖丢失的文本。 */
    @Test
    void eventBudgetFailureDoesNotReportSuccessfulCompletion() {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        var properties = new ChatMailboxProperties(); properties.setEventMaxChars(4096);
        var run = new MailboxAgentRun(store, claim(store, "chat", "r1", "worker"), properties);
        run.subscribe(reactor.core.publisher.Flux.range(0, 8).map(index -> new ChatResponse(List.of())),
                response -> run.emit(AgentEvent.message("长".repeat(1000))), run::complete);
        assertThat(store.find("1", "r1").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
    }

    /** 请求停止之后，同步回调尚未返回时不能回收物理活动槽。 */
    @Test
    void stoppedRequestSettlesOnlyAfterCallbackActuallyReturns() throws Exception {
        var store = new ChatMailboxTestStore();
        var run = new MailboxAgentRun(store, claim(store, "chat", "r1", "worker"), new ChatMailboxProperties());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<?> started = worker.submit(() -> run.invoke(() -> { entered.countDown(); waitFor(release); }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            run.interrupt("停止");
            assertThat(run.completion()).isCompleted();
            assertThat(run.settled()).isNotDone();
            release.countDown(); started.get(5, TimeUnit.SECONDS);
            assertThat(run.settled()).isCompleted();
        } finally { release.countDown(); worker.shutdownNow(); }
    }

    /** 活动槽满时仍处理排队超时，不把 TTL 检查绑在任务领取之后。 */
    @Test
    void queuedRequestExpiresEvenWhenEveryActiveSlotIsOccupied() {
        try (World world = new World()) {
            world.properties.setMaxActiveRuns(2); world.properties.setMaxWaitSeconds(1);
            ChatMailbox mailbox = world.node();
            mailbox.enqueue("1", "a", input("a", "a"), ChatMailboxStore.Kind.CHAT);
            mailbox.enqueue("2", "b", input("b", "b"), ChatMailboxStore.Kind.CHAT);
            await(() -> world.runs.size() == 2);
            mailbox.enqueue("3", "c", input("waiting", "waiting"), ChatMailboxStore.Kind.CHAT);
            world.store.advance(Duration.ofSeconds(2)); mailbox.tick();
            assertThat(world.store.find("3", "waiting").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(world.inputs).doesNotContain("waiting");
        }
    }

    /** 启动队列拒绝执行时保留已接受消息，不退回请求线程运行模型。 */
    @Test
    void rejectedExecutorLeavesMessageQueuedWithoutCallingModel() {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        ChatRateLimiter limiter = mock(ChatRateLimiter.class); when(limiter.tryAcquire(anyString())).thenReturn(true);
        ExecutorService worker = mock(ExecutorService.class);
        doThrow(new RejectedExecutionException()).when(worker).execute(any(Runnable.class));
        ScheduledExecutorService schedule = Executors.newSingleThreadScheduledExecutor();
        ChatService chats = mock(ChatService.class);
        ChatMailbox mailbox = new ChatMailbox(store, new ChatMailboxProperties(), chats, mock(ContextBuilder.class),
                mock(MessageMemory.class), limiter, schedule, worker);
        try {
            mailbox.enqueue("1", "chat", input("waiting", "waiting"), ChatMailboxStore.Kind.CHAT);
            assertThat(store.find("1", "waiting").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.QUEUED);
            verifyNoInteractions(chats);
        } finally { mailbox.close(); schedule.shutdownNow(); }
    }

    /** 会话格式的大小写别名进入同一个执行队列，不因客户端 UUID 表示形式分裂执行权。 */
    @Test
    void newSessionCaseAliasesShareCanonicalMailbox() {
        try (World world = new World()) {
            ChatMailbox mailbox = world.node();
            assertThat(mailbox.enqueue("1", "CHAT", input("first", "first"), ChatMailboxStore.Kind.CHAT).command().chatId()).isEqualTo("chat");
            await(() -> world.runs.size() == 1);
            mailbox.enqueue("1", "chat", input("second", "second"), ChatMailboxStore.Kind.CHAT);
            assertThat(world.store.find("1", "second").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.QUEUED);
            assertThat(world.runs).hasSize(1);
        }
    }

    /** 续租间隔和执行资源关系不合法时启动失败，不能带着不安全配置运行。 */
    @Test
    void mailboxConfigurationRejectsUnsafeLeaseAndCapacity() {
        ChatMailboxProperties properties = new ChatMailboxProperties();
        assertThatCode(properties::afterPropertiesSet).doesNotThrowAnyException();
        properties.setHeartbeatSeconds(10);
        assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(IllegalArgumentException.class);
        properties.setHeartbeatSeconds(5); properties.setMaxActiveRuns(1);
        assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(IllegalArgumentException.class);
    }

    /** 表情代理对刚好跨越合并边界时，所有事件都能独立按 UTF-8 编码，并重组回完整原文。 */
    @Test
    void unicodeProxyPairIsNotSplitAtExactChunkBoundary() {
        ChatMailboxTestStore store = new ChatMailboxTestStore();
        ChatMailboxProperties properties = new ChatMailboxProperties(); properties.setMessageChunkChars(64);
        MailboxAgentRun run = new MailboxAgentRun(store, claim(store, "chat", "r1", "worker"), properties);
        run.emit(AgentEvent.message("a".repeat(63) + "\uD83D"));
        run.emit(AgentEvent.message("\uDE00")); run.complete();
        List<String> chunks = store.page("1", "r1", 0, 64).events().stream().map(ChatMailboxStore.Event::value)
                .filter(event -> event.type().equals("message")).map(event -> (String) event.payload()).toList();
        assertThat(String.join("", chunks)).isEqualTo("a".repeat(63) + "😀");
        assertThat(chunks).allSatisfy(chunk -> assertThat(new String(chunk.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(chunk));
    }

    private static ChatParamDTO input(String text, String id) { return new ChatParamDTO(text, id, null, null, null); }
    private static ChatMailboxStore.Claim claim(ChatMailboxTestStore store, String chatId, String id, String owner) {
        store.enqueue(new ChatMailboxStore.Command(id, chatId, "1", "prompt", ChatMailboxStore.Kind.CHAT, null, null, null), 32);
        return store.claim(chatId, owner, 30, 600).orElseThrow();
    }
    private static void waitFor(CountDownLatch latch) {
        try { if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("测试等待超时"); }
        catch (InterruptedException failure) { Thread.currentThread().interrupt(); throw new IllegalStateException(failure); }
    }
    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
        assertThat(condition.getAsBoolean()).isTrue();
    }

    /** 两个节点拥有独立线程和本地活动表，只共享外部存储与被替换的业务路由。 */
    private static final class World implements AutoCloseable {
        final ChatMailboxTestStore store = new ChatMailboxTestStore();
        final ChatMailboxProperties properties = new ChatMailboxProperties();
        final ChatService chats = mock(ChatService.class);
        final ContextBuilder context = mock(ContextBuilder.class);
        final MessageMemory memory = mock(MessageMemory.class);
        final ChatRateLimiter limiter = mock(ChatRateLimiter.class);
        final List<MailboxAgentRun> runs = new CopyOnWriteArrayList<>();
        final List<String> inputs = new CopyOnWriteArrayList<>();
        final List<ChatMailbox> nodes = new ArrayList<>();
        final List<ExecutorService> executors = new ArrayList<>();
        World() {
            properties.setWorkerThreads(2); properties.setMaxActiveRuns(8); properties.setPollMillis(50); properties.setEventPageSize(2);
            when(limiter.tryAcquire(anyString())).thenReturn(true);
            doAnswer(invocation -> {
                inputs.add(invocation.<ChatParamDTO>getArgument(1).getPrompt());
                runs.add(invocation.getArgument(2));
                return null;
            }).when(chats).chat(anyString(), any(), any(), anyString(), any());
        }
        ChatMailbox node() {
            ScheduledExecutorService schedule = Executors.newScheduledThreadPool(2);
            ExecutorService executor = Executors.newFixedThreadPool(2);
            executors.add(schedule); executors.add(executor);
            ChatMailbox mailbox = new ChatMailbox(store, properties, chats, context, memory, limiter, schedule, executor);
            nodes.add(mailbox); mailbox.start(); return mailbox;
        }
        @Override public void close() { nodes.forEach(ChatMailbox::close); executors.forEach(ExecutorService::shutdownNow); }
    }
}
