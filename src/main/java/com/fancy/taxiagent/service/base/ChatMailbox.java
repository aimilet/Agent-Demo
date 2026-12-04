/** 会话邮箱调度：跨实例领取单会话执行权，异步启动 Agent，并从持久化事件提供可重连响应。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import com.fancy.taxiagent.agentbase.execution.MailboxAgentRun;
import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fancy.taxiagent.agentbase.task.ChatIntent;
import com.fancy.taxiagent.agentbase.task.TaskRules;
import com.fancy.taxiagent.agentbase.memory.ContextBuilder;
import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agents.AgentStreamSupport;
import com.fancy.taxiagent.config.ChatMailboxProperties;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.dto.ChatParamDTO;
import com.fancy.taxiagent.service.ChatService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@Service
@Slf4j
public class ChatMailbox {
    private final ChatMailboxStore store;
    private final ChatMailboxProperties properties;
    private final ChatService chats;
    private final ContextBuilder context;
    private final MessageMemory memory;
    private final ChatRateLimiter limiter;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService executor;
    private final Semaphore permits;
    private final Set<String> launching = ConcurrentHashMap.newKeySet();
    private final Map<String, MailboxAgentRun> active = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean pollFailed = new AtomicBoolean();
    private final AtomicBoolean queueSaturated = new AtomicBoolean();
    private final String instance = UUID.randomUUID().toString();
    private ScheduledFuture<?> polling;

    public ChatMailbox(ChatMailboxStore store, ChatMailboxProperties properties, ChatService chats,
            ContextBuilder context, MessageMemory memory, ChatRateLimiter limiter,
            @Qualifier("chatMailboxScheduler") ScheduledExecutorService scheduler,
            @Qualifier("chatMailboxExecutor") ExecutorService executor) {
        this.store = store;
        this.properties = properties;
        this.chats = chats;
        this.context = context;
        this.memory = memory;
        this.limiter = limiter;
        this.scheduler = scheduler;
        this.executor = executor;
        this.permits = new Semaphore(properties.getMaxActiveRuns());
    }

    /** 重启从数据库待办恢复，轮询不在调度线程调用模型。 */
    @PostConstruct
    public void start() { polling = scheduler.scheduleWithFixedDelay(this::tick, 0, properties.getPollMillis(), TimeUnit.MILLISECONDS); }

    /** 提交与观察解耦：取消 HTTP 订阅不会丢弃已经可靠入队的工作。 */
    public Flux<AgentEvent> submit(String userId, String chatId, ChatParamDTO input, ChatMailboxStore.Kind kind) {
        return Mono.fromCallable(() -> enqueue(userId, chatId, input, kind)).subscribeOn(Schedulers.boundedElastic())
                .flatMapMany(request -> observe(userId, request.command().requestId(), 0))
                .onErrorResume(failure -> Flux.just(AgentEvent.error(AgentStreamSupport.publicMessage(failure))));
    }

    /** 先验证类型、范围与归属，再执行去重和有界入队；同一请求 ID 重连不重复消耗模型额度。 */
    public ChatMailboxStore.Request enqueue(String userId, String chatId, ChatParamDTO input, ChatMailboxStore.Kind kind) {
        validateIdentity(userId, chatId);
        if (input == null) throw new MailboxException("消息不能为空。");
        context.validateUserInput(input.getPrompt());
        String requestId = input.getRequestId() == null ? UUID.randomUUID().toString() : input.getRequestId();
        validateRequestId(requestId);
        if (input.getConfirmationId() != null) validateRequestId(input.getConfirmationId());
        TaskRules.identity(userId, chatId, input.getTaskId());
        if (input.getIntentHint() != null) ChatIntent.parse(input.getIntentHint());
        chatId = store.canonicalChat(userId, chatId);
        memory.requireAccess(userId, chatId, kind != ChatMailboxStore.Kind.RESUME);
        var command = new ChatMailboxStore.Command(requestId, chatId, userId, input.getPrompt(), kind, input.getConfirmationId(),
                input.getTaskId(), input.getIntentHint());
        Optional<ChatMailboxStore.Request> existing = store.find(userId, requestId);
        if (existing.isPresent()) {
            if (!existing.get().command().equals(command)) throw new MailboxException("请求 ID 已用于其他内容。");
            return existing.get();
        }
        if (!limiter.tryAcquire(userId)) throw new MailboxException("消息发送得太快，请稍后再发送。");
        ChatMailboxStore.Request request = store.enqueue(command, properties.getPendingPerChat());
        tick();
        return request;
    }

    /** 每个页面只读取有限事件，客户端游标在页面业务事件之后发送，终态事件全部读取后才关闭。 */
    public Flux<AgentEvent> observe(String userId, String requestId, long after) {
        validateIdentity(userId, "request");
        validateRequestId(requestId);
        if (after < 0) throw new MailboxException("事件游标非法。");
        AtomicLong cursor = new AtomicLong(after);
        return Flux.interval(Duration.ZERO, Duration.ofMillis(properties.getPollMillis()))
                .onBackpressureDrop()
                .concatMap(tick -> Mono.fromCallable(() -> store.page(userId, requestId, cursor.get(), properties.getEventPageSize()))
                        .subscribeOn(Schedulers.boundedElastic()).map(page -> {
                            if (!page.events().isEmpty()) cursor.set(page.events().getLast().sequence());
                            return page;
                        }), 1)
                .takeUntil(page -> page.request().status().terminal()
                        && (page.events().isEmpty() ? cursor.get() : page.events().getLast().sequence()) >= page.request().lastEvent())
                .concatMap(page -> {
                    List<AgentEvent> events = new ArrayList<>();
                    for (ChatMailboxStore.Event event : page.events()) events.add(event.value());
                    if (!page.events().isEmpty()) {
                        events.add(new AgentEvent("cursor", Map.of("requestId", requestId, "after", page.events().getLast().sequence())));
                    }
                    return Flux.fromIterable(events);
                }, 1).onErrorResume(failure -> Flux.just(AgentEvent.error(AgentStreamSupport.publicMessage(failure))));
    }

    /** 停止接口只记意图，排队取消不执行，活动停止由执行者和临界段规则共同处理。 */
    public void cancel(String userId, String requestId) {
        validateIdentity(userId, "request");
        validateRequestId(requestId);
        store.cancel(userId, requestId);
        active.values().forEach(MailboxAgentRun::pulse);
    }

    /** 只读接口也采用会话规范身份，防止大小写别名查到另一组任务。 */
    public String canonicalChat(String userId, String chatId) {
        validateIdentity(userId, chatId);
        return store.canonicalChat(userId, chatId);
    }

    /** 有界领取活动段，重复轮询只在故障状态变化时记录日志。 */
    public void tick() {
        if (closed.get()) return;
        try {
            store.expirePending(properties.getMaxWaitSeconds(), 64);
            for (String chatId : store.pendingChats(properties.getMaxActiveRuns())) {
                if (!launching.add(chatId)) continue;
                if (!permits.tryAcquire()) { launching.remove(chatId); break; }
                try {
                    executor.execute(() -> launch(chatId));
                    if (queueSaturated.getAndSet(false)) log.info("邮箱启动队列已恢复");
                } catch (RejectedExecutionException rejected) {
                    launching.remove(chatId);
                    permits.release();
                    if (queueSaturated.compareAndSet(false, true)) log.warn("邮箱启动队列已满，保留持久化待办");
                }
            }
            if (pollFailed.getAndSet(false)) log.info("会话邮箱轮询已恢复");
        } catch (RuntimeException failure) {
            if (pollFailed.compareAndSet(false, true)) log.warn("会话邮箱轮询暂停: type={}", failure.getClass().getSimpleName());
        }
    }

    /** Java 启动调用返回后仍保留活动槽，直到 AgentRun 的真实完成信号到达。 */
    private void launch(String chatId) {
        MailboxAgentRun run = null;
        try {
            if (closed.get()) return;
            Optional<ChatMailboxStore.Claim> claimed = store.claim(chatId, instance, properties.getLeaseSeconds(), properties.getMaxWaitSeconds());
            if (claimed.isEmpty()) return;
            run = new MailboxAgentRun(store, claimed.get(), properties);
            MailboxAgentRun execution = run;
            active.put(chatId, run);
            AtomicReference<ScheduledFuture<?>> heartbeat = new AtomicReference<>();
            run.settled().whenComplete((status, failure) -> {
                ScheduledFuture<?> timer = heartbeat.get();
                if (timer != null) timer.cancel(false);
                active.remove(chatId, execution);
                launching.remove(chatId);
                permits.release();
            });
            heartbeat.set(scheduler.scheduleWithFixedDelay(run::pulse, properties.getHeartbeatSeconds(),
                    properties.getHeartbeatSeconds(), TimeUnit.SECONDS));
            if (run.completion().isDone()) heartbeat.get().cancel(false);
            if (closed.get()) { run.interrupt("服务正在停止，请根据已保存结果继续。"); return; }
            var command = claimed.get().request().command();
            ChatParamDTO parameter = new ChatParamDTO(command.prompt(), command.requestId(), command.confirmationId(), command.taskId(), command.intentHint());
            log.info("开始会话请求: chatId={}, requestId={}", chatId, command.requestId());
            MailboxAgentRun driver = run;
            driver.invoke(() -> {
                switch (command.kind()) {
                    case RESUME -> chats.resume(chatId, parameter, driver, command.userId());
                    case ORDER, DAILY, CHAT -> chats.chat(chatId, parameter, driver, command.userId(), command.kind());
                }
            });
        } catch (Throwable failure) {
            if (run != null) AgentStreamSupport.fail(run, failure);
            else log.warn("会话请求领取失败: type={}", failure.getClass().getSimpleName());
        } finally {
            if (run == null) { launching.remove(chatId); permits.release(); }
        }
    }

    /** 应用关闭停止本地生成，已入队消息留在数据库；临界段不自动重放。 */
    @PreDestroy
    public void close() {
        closed.set(true);
        if (polling != null) polling.cancel(false);
        active.values().forEach(run -> run.interrupt("服务正在停止，请根据已保存结果继续。"));
    }

    /** 用户和会话 ID 在进入持久化层之前做完整边界校验。 */
    private void validateIdentity(String userId, String chatId) {
        if (userId == null || !userId.matches("[0-9]{1,19}") || chatId == null || !chatId.matches("[A-Za-z0-9_-]{1,36}"))
            throw new MailboxException("用户或会话身份非法。");
        try { if (Long.parseLong(userId) <= 0) throw new NumberFormatException(); }
        catch (NumberFormatException invalid) { throw new MailboxException("用户身份超出允许范围。"); }
    }

    /** 请求与确认身份是大小写敏感的短字符串，禁止路径、空格和超长输入。 */
    private void validateRequestId(String requestId) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,64}")) throw new MailboxException("请求或确认 ID 非法。");
    }
}
