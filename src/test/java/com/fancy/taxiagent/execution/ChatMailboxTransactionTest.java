/** 邮箱事务边界回归：使用真实 Spring 事务生命周期，模拟存储提交失败，核对缓存、检查点和工具隔离。 */
package com.fancy.taxiagent.execution;

import com.fancy.taxiagent.agentbase.chatinfo.ChatManager;
import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.config.ChatMailboxProperties;
import com.fancy.taxiagent.mapper.ChatToolResponseMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatMailboxTransactionTest {
    /** 权威事务提交之前，外部读者和偏好工作不能看到尚未提交的用户消息。 */
    @Test
    void historyCacheAndPreferenceEventWaitForCommit() {
        var fixture = new Fixture();
        fixture.transactions.executeWithoutResult(status -> {
            fixture.memory.save("1", "chat", List.of(new UserMessage("以后优先专车")));
            assertThat(fixture.heap.getAll("chat")).isEmpty();
            verify(fixture.redis, never()).append(anyString(), anyList(), any(Duration.class));
            verify(fixture.events, never()).publishEvent(any(HistoryPersisted.class));
        });
        assertThat(fixture.heap.getAll("chat")).extracting(Message::getText).containsExactly("以后优先专车");
        verify(fixture.redis).append(eq("chat"), anyList(), any(Duration.class));
        verify(fixture.events).publishEvent(any(HistoryPersisted.class));
    }

    /** 反馈事务回滚时，不留下只存在于缓存中的确认，也不提前触发偏好整理。 */
    @Test
    void rolledBackHistoryDoesNotPublishCacheOrPreferenceWork() {
        var fixture = new Fixture();
        assertThatThrownBy(() -> fixture.transactions.executeWithoutResult(status -> {
            fixture.memory.save("1", "chat", List.of(new UserMessage("确认")));
            throw new IllegalStateException("模拟确认消费失败");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(fixture.heap.getAll("chat")).isEmpty();
        verify(fixture.redis, never()).append(anyString(), anyList(), any(Duration.class));
        verify(fixture.events, never()).publishEvent(any(HistoryPersisted.class));
    }

    /** 回滚的工具反馈原文不进入缓存，后续真正提交的反馈才可通过调用 ID 回查。 */
    @SuppressWarnings("unchecked")
    @Test
    void rolledBackConfirmationDoesNotLeaveToolResultInCache() {
        var fixture = new Fixture();
        var redis = mock(StringRedisTemplate.class);
        var values = (ValueOperations<String, String>) mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var tools = new ToolResponseMemory(redis, mock(ChatToolResponseMapper.class), fixture.properties,
                mock(com.fancy.taxiagent.agentbase.task.ChatTaskStore.class));
        var task = new com.fancy.taxiagent.agentbase.task.TaskContext("1", "chat", "request", "order",
                com.fancy.taxiagent.agentbase.task.ChatIntent.ORDER, com.fancy.taxiagent.agentbase.task.TaskAction.CONFIRM, null, "quote", 0, true);
        fixture.transactions.executeWithoutResult(status -> {
            tools.save("confirm", task, "未提交的确认");
            verify(values, never()).set(anyString(), anyString(), any(Duration.class));
            status.setRollbackOnly();
        });
        assertThat(tools.get("confirm", task)).isNull();
        fixture.transactions.executeWithoutResult(status -> tools.save("confirm", task, "已提交的确认"));
        assertThat(tools.get("confirm", task)).isEqualTo("已提交的确认");
        verify(values).set(anyString(), eq("已提交的确认"), any(Duration.class));
    }

    /** 外层事务回滚不能推进保存游标；下次保存必须重写事实，并且成功后不重复写入。 */
    @Test
    void checkpointRollbackDoesNotSkipLaterFactPersistence() {
        var fixture = new Fixture();
        List<Message> history = new ArrayList<>(List.of(new UserMessage("确认")));
        fixture.transactions.executeWithoutResult(status -> {
            fixture.run.checkpoint(history, 0, fixture.memory);
            assertThat(HistorySource.id(history.getFirst())).isZero();
            status.setRollbackOnly();
        });
        assertThat(HistorySource.id(history.getFirst())).isZero();
        fixture.run.checkpoint(history, 0, fixture.memory);
        assertThat(HistorySource.id(history.getFirst())).isPositive();
        fixture.run.checkpoint(history, 0, fixture.memory);
        verify(fixture.mysql, times(2)).append(eq("1"), eq("chat"), anyList());
    }

    /** 提交结果未知时，不能把重新保存检查点当作安全重试，更不能放行新的业务写入。 */
    @Test
    void unknownCheckpointCommitQuarantinesWithoutAutomaticResave() {
        var fixture = new Fixture();
        fixture.manager.failNextCommit = true;
        List<Message> history = pairedHistory();
        assertThatThrownBy(() -> fixture.run.critical(history, 0, fixture.memory, () -> {}))
                .isInstanceOf(TransactionSystemException.class);
        verify(fixture.mysql).append(eq("1"), eq("chat"), anyList());
        assertThat(HistorySource.id(history.getFirst())).isZero();
        verify(fixture.store).finish(eq(fixture.claim), eq(ChatMailboxStore.Status.FAILED), anyString(), isNull(), eq(true));
        assertThat(fixture.run.completion()).isCompletedWithValue(ChatMailboxStore.Status.FAILED);
    }

    /** 缓存更新在提交后失败时，已经提交的检查点仍须记住，不能再次追加同一工具事实。 */
    @Test
    void committedCheckpointIsNotDuplicatedWhenCacheRefreshFails() {
        var fixture = new Fixture();
        doThrow(new IllegalStateException("模拟缓存不可用")).when(fixture.redis)
                .append(anyString(), anyList(), any(Duration.class));
        List<Message> history = pairedHistory();
        assertThatThrownBy(() -> fixture.run.critical(history, 0, fixture.memory, () -> {}))
                .isInstanceOf(IllegalStateException.class);
        verify(fixture.mysql).append(eq("1"), eq("chat"), anyList());
        assertThat(HistorySource.id(history.getFirst())).isPositive();
        verify(fixture.store).finish(eq(fixture.claim), eq(ChatMailboxStore.Status.FAILED), anyString(), isNull(), eq(false));
    }

    /** 严重错误也不能证明写工具未产生副作用，保存中断配对并隔离后继续向上传播。 */
    @Test
    void fatalToolErrorRetainsQuarantineAndPairedInterruptionFact() {
        var fixture = new Fixture();
        var call = new AssistantMessage.ToolCall("write", "function", "createOrder", "{}");
        List<Message> history = new ArrayList<>(List.of(new UserMessage("创建订单"),
                AssistantMessage.builder().content("").toolCalls(List.of(call)).build()));
        var failure = new AssertionError("模拟已开始工具的严重错误");
        assertThatThrownBy(() -> fixture.run.critical(history, 0, fixture.memory,
                () -> fixture.run.tool(call, () -> { throw failure; }))).isSameAs(failure);
        assertThat(history.getLast()).isInstanceOf(ToolResponseMessage.class);
        verify(fixture.store).finish(eq(fixture.claim), eq(ChatMailboxStore.Status.FAILED), anyString(), isNull(), eq(true));
        verify(fixture.store).endCritical(fixture.claim, false);
    }

    /** 完整业务调用组作为回滚或提交失败时需要保护的事实。 */
    private static List<Message> pairedHistory() {
        return new ArrayList<>(List.of(new UserMessage("创建订单"), AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("write", "function", "createOrder", "{}"))).build(),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("write", "createOrder", "订单结果"))).build()));
    }

    /** Spring 负责真实的同步回调顺序；数据库与缓存仅提供可控的提交和故障结果。 */
    private static final class Fixture {
        final CommitManager manager = new CommitManager();
        final TransactionTemplate transactions = new TransactionTemplate(manager);
        final ChatMailboxStore store = mock(ChatMailboxStore.class);
        final ChatMailboxStore.Claim claim = new ChatMailboxStore.Claim(new ChatMailboxStore.Request(1,
                new ChatMailboxStore.Command("request", "chat", "1", "创建订单", ChatMailboxStore.Kind.CHAT, null, null, null),
                ChatMailboxStore.Status.RUNNING, null, 0), "worker", 1);
        final ChatContextProperties properties = new ChatContextProperties();
        final HeapMemory heap = new HeapMemory(properties);
        final RedisMemory redis = mock(RedisMemory.class);
        final MysqlMemory mysql = mock(MysqlMemory.class);
        final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        final MessageMemory memory = new MessageMemory(heap, redis, mysql, mock(ChatManager.class),
                new ToolResultView(properties, new ContextTokenBudget(properties)), properties, events);
        final MailboxAgentRun run = new MailboxAgentRun(store, claim, new ChatMailboxProperties());

        @SuppressWarnings("unchecked")
        Fixture() {
            AtomicLong ids = new AtomicLong();
            when(mysql.append(anyString(), anyString(), anyList())).thenAnswer(invocation ->
                    invocation.<List<Message>>getArgument(2).stream().map(message -> HistorySource.withId(message, ids.incrementAndGet())).toList());
            when(store.guarded(any(), anyBoolean(), any(Supplier.class))).thenAnswer(invocation -> {
                Supplier<?> work = invocation.getArgument(2);
                return TransactionSynchronizationManager.isSynchronizationActive() ? work.get()
                        : transactions.execute(status -> work.get());
            });
        }
    }

    /** 无外部数据库的事务资源：提交失败按 Spring 的 UNKNOWN 状态触发同步回调。 */
    private static final class CommitManager extends AbstractPlatformTransactionManager {
        boolean failNextCommit;
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object transaction, TransactionDefinition definition) {}
        @Override protected void doCommit(DefaultTransactionStatus status) {
            if (failNextCommit) { failNextCommit = false; throw new TransactionSystemException("模拟数据库提交结果未知"); }
        }
        @Override protected void doRollback(DefaultTransactionStatus status) {}
    }
}
