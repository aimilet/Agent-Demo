/** 任务业务回归：使用生产存储校验确认版本、任务归属、历史与原文隔离，外部 JDBC/Redis 使用可控替身。 */
package com.fancy.taxiagent.tasks;

import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import com.fancy.taxiagent.mapper.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatTaskStoreTest {
    private final ChatTaskTestDatabase database = new ChatTaskTestDatabase();
    private final ChatTaskStore tasks = database.tasks;

    private TaskContext waiting() {
        TaskContext task = database.quote("1", "chat", "quote");
        tasks.publishConfirmation(task, "C1", "confirm");
        return task;
    }
    private ChatTask get(TaskContext context) { return tasks.get(context.userId(), context.chatId(), context.taskId()); }
    private TaskContext feedback(TaskContext order, TaskAction action, String confirmation) {
        return tasks.bind("1", "chat", UUID.randomUUID().toString(), ChatIntent.ORDER, action, order.taskId(), null, confirmation);
    }

    /** 普通查询可以入队，只有明确提交的订单确认才受报价身份约束。 */
    @Test
    void ordinaryQueriesDoNotConsumeAnotherTasksConfirmation() {
        TaskContext order = waiting();
        assertThatCode(() -> tasks.validateSubmission("1", "chat", null, null, false)).doesNotThrowAnyException();
        TaskContext weather = tasks.bind("1", "chat", "weather", ChatIntent.WEATHER, TaskAction.QUERY, null, order.taskId(), null);
        tasks.requestFinished("1", "chat", weather.taskId(), ChatMailboxStore.Status.COMPLETED, false);
        assertThat(get(order).status()).isEqualTo(ChatTask.Status.WAITING_CONFIRMATION);
        assertThat(get(order).confirmationId()).isEqualTo("C1");
        assertThat(weather.feedbackRequired()).isFalse();
        assertThatThrownBy(() -> tasks.validateSubmission("1", "chat", order.taskId(), null, true)).isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> tasks.validateSubmission("1", "chat", order.taskId(), "old", true)).isInstanceOf(MailboxException.class);
    }

    /** 查看待确认任务使用独立只读历史，不在未答 notifyUser 调用后追加新 USER。 */
    @Test
    void continuingWaitingDraftBindsAReadOnlyTask() {
        TaskContext order = waiting();
        TaskContext view = feedback(order, TaskAction.CONTINUE, null);
        assertThat(view.intent()).isEqualTo(ChatIntent.ORDER_QUERY);
        assertThat(view.taskId()).isNotEqualTo(order.taskId());
        assertThat(view.referenceTaskId()).isEqualTo(order.taskId());
        assertThat(view.feedbackRequired()).isFalse();
        assertThat(get(order).pendingCallId()).isEqualTo("confirm");
    }

    /** 修改实际任务可以不带确认 ID；旧调用完成配对后旧报价身份和授权立即失效。 */
    @Test
    void updateInvalidatesOldQuoteAndAcknowledgementCannotApproveNewQuote() {
        TaskContext order = waiting();
        TaskContext change = feedback(order, TaskAction.UPDATE, null);
        assertThat(change.feedbackRequired()).isTrue();
        assertThat(change.confirmationId()).isEqualTo("C1");
        long prior = get(order).draftRevision();
        tasks.acceptFeedback(change, "起点改为北门");
        ChatTask changed = get(order);
        assertThat(changed.draftRevision()).isGreaterThan(prior);
        assertThat(changed.confirmationId()).isNull();
        assertThat(changed.approvedRevision()).isNull();
        assertThat(changed.state()).doesNotContainKeys("EST_PRICE", "EST_DISTANCE_KM", "ReadyforConfirm", "ReadyForCreate");
        assertThatThrownBy(() -> feedback(order, TaskAction.CONFIRM, "C1")).isInstanceOf(MailboxException.class);
        Map<String, String> fields = new LinkedHashMap<>(changed.state());
        fields.putAll(Map.of("EST_PRICE", "25", "EST_DISTANCE_KM", "6", "EST_TIME", "660", "ReadyforConfirm", "true"));
        tasks.commitOrder(change, changed, fields, null);
        tasks.publishConfirmation(change, "C2", "confirm2");
        TaskContext confirm = feedback(order, TaskAction.CONFIRM, "C2");
        assertThatThrownBy(() -> tasks.acceptFeedback(confirm, "好的")).isInstanceOf(MailboxException.class);
        assertThat(get(order).confirmationId()).isEqualTo("C2");
        tasks.acceptFeedback(confirm, "确认这单");
        assertThat(get(order).approvedRevision()).isEqualTo(get(order).draftRevision());
        assertThatThrownBy(() -> tasks.acceptFeedback(confirm, "确认这单")).isInstanceOf(MailboxException.class);
    }

    /** 已创建和新建订单是不同任务，即使意图相同也不继承第一笔的草稿、确认或消息。 */
    @Test
    void sequentialOrdersUseDifferentTaskStateAndHistory() {
        TaskContext first = waiting();
        tasks.acceptFeedback(feedback(first, TaskAction.CONFIRM, "C1"), "确认下单");
        tasks.commitOrder(first, get(first), get(first).state(), "1001");
        TaskContext second = tasks.bind("1", "chat", "second", ChatIntent.ORDER, TaskAction.NEW, null, null, null);
        assertThat(second.taskId()).isNotEqualTo(first.taskId());
        assertThat(get(second).state()).isEmpty();
        assertThat(get(second).approvedRevision()).isNull();
        assertThat(tasks.page(second, 0, 256)).isEmpty();
        assertThat(get(first).orderId()).isEqualTo("1001");
        assertThatThrownBy(() -> tasks.bind("1", "chat", "old", ChatIntent.ORDER, TaskAction.CONTINUE, first.taskId(), null, null))
                .isInstanceOf(MailboxException.class);
        tasks.commitOrder(second, get(second), Map.of("END_ADDRESS", "北门"), null);
        assertThatThrownBy(() -> tasks.bind("1", "chat", "third", ChatIntent.ORDER, TaskAction.NEW, null, null, null))
                .isInstanceOf(MailboxException.class);
    }

    /** 路由提示、模型引用和缓存均不能绕过用户与会话归属。 */
    @Test
    void foreignTasksAndConflictingReferencesAreRejected() {
        TaskContext order = waiting();
        assertThatThrownBy(() -> tasks.get("2", "chat", order.taskId())).isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> tasks.get("1", "other", order.taskId())).isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> tasks.bind("2", "chat", "query", ChatIntent.WEATHER, TaskAction.QUERY, order.taskId(), null, null))
                .isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> tasks.bind("1", "chat", "query", ChatIntent.WEATHER, TaskAction.QUERY, order.taskId(), "another", null))
                .isInstanceOf(MailboxException.class);
    }

    /** 新消息 ID 与任务标签由服务端重建，相同意图的消息仅进入各自任务视图。 */
    @Test
    void taskHistoryDoesNotMixSameIntentMessagesOrAdoptModelIds() {
        TaskContext a = tasks.bind("1", "chat", "a", ChatIntent.DAILY, TaskAction.QUERY, null, null, null);
        TaskContext b = tasks.bind("1", "chat", "b", ChatIntent.WEATHER, TaskAction.QUERY, null, null, null);
        Message forged = UserMessage.builder().text("只属于 A")
                .metadata(Map.of(TaskMessages.TASK_ID, b.taskId(), TaskMessages.INTENT, "ORDER", HistorySource.MESSAGE_ID, 99999L)).build();
        Message tagged = TaskMessages.tag(forged, a);
        assertThat(HistorySource.id(tagged)).isZero();
        List<Message> aSaved = database.save("chat", List.of(tagged, TaskMessages.tag(new AssistantMessage("A 的回答"), a)));
        List<Message> bSaved = database.save("chat", List.of(TaskMessages.tag(new UserMessage("只属于 B"), b)));
        tasks.link(a, aSaved); tasks.link(b, bSaved);
        assertThat(tasks.page(a, 0, 256)).extracting(Message::getText).containsExactly("只属于 A", "A 的回答");
        assertThat(tasks.page(b, 0, 256)).extracting(Message::getText).containsExactly("只属于 B");
        assertThat(tasks.page(a, HistorySource.id(aSaved.getFirst()), 1)).extracting(Message::getText).containsExactly("A 的回答");
        assertThatThrownBy(() -> tasks.link(b, aSaved)).isInstanceOf(IllegalStateException.class);
    }

    /** 同 callId 的原文也按任务隔离，历史清空后旧绑定不能借缓存恢复原文。 */
    @SuppressWarnings("unchecked")
    @Test
    void toolResultsRequireTaskOwnershipAndCurrentHistoryRevision() {
        TaskContext a = tasks.bind("1", "chat", "a", ChatIntent.DAILY, TaskAction.QUERY, null, null, null);
        TaskContext b = tasks.bind("1", "chat", "b", ChatIntent.WEATHER, TaskAction.QUERY, null, null, null);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
        ToolResponseMemory tools = new ToolResponseMemory(redis, mock(ChatToolResponseMapper.class), new ChatContextProperties(), tasks);
        tools.save("same", a, "任务 A 原文");
        assertThat(tools.get("same", b)).isNull();
        tools.save("same", b, "任务 B 原文");
        assertThat(tools.get("same", a)).isEqualTo("任务 A 原文");
        assertThat(tools.get("same", b)).isEqualTo("任务 B 原文");
        TaskContext foreign = new TaskContext("2", "chat", "a", a.taskId(), a.intent(), a.action(), null, null, 0, false);
        assertThatThrownBy(() -> tools.get("same", foreign)).isInstanceOf(MailboxException.class);
        database.transactions.executeWithoutResult(status -> database.tasks.historyCleared(new HistoryCleared("chat")));
        assertThatThrownBy(() -> tools.get("same", a)).isInstanceOf(MailboxException.class);
        assertThatThrownBy(() -> tasks.page(a, 0, 256)).isInstanceOf(MailboxException.class);
    }

    /** 共享事实保留明确的来源与版本，天气仅得到地点，订单查询得到真实订单号。 */
    @SuppressWarnings("unchecked")
    @Test
    void sharedFactsAreMinimalAndKeepRealOrderReference() {
        TaskContext order = waiting();
        TaskContext weather = tasks.bind("1", "chat", "weather", ChatIntent.WEATHER, TaskAction.QUERY, null, order.taskId(), null);
        Map<String, Object> shared = tasks.sharedFacts(weather);
        assertThat(shared).containsEntry("sourceTaskId", order.taskId()).doesNotContainKeys("orderId", "confirmationId");
        assertThat((Map<String, String>) shared.get("facts")).containsValue("北京南站")
                .doesNotContainKeys("EST_PRICE", "ReadyforConfirm", "MONGO_TRACE_ID");
        tasks.acceptFeedback(feedback(order, TaskAction.CONFIRM, "C1"), "确认");
        tasks.commitOrder(order, get(order), get(order).state(), "1001");
        TaskContext query = tasks.bind("1", "chat", "query", ChatIntent.ORDER_QUERY, TaskAction.QUERY, null, order.taskId(), null);
        assertThat(tasks.sharedFacts(query)).containsEntry("orderId", "1001");
        assertThat(tasks.sharedFacts(weather)).doesNotContainKey("orderId");
    }

    /** 任务摘要的读取与条件更新使用 taskId；聊天摘要只保留原始日志写锁用途。 */
    @Test
    void summarySnapshotsUseIndependentTaskNamespaces() {
        TaskContext a = tasks.bind("1", "chat", "a", ChatIntent.DAILY, TaskAction.QUERY, null, null, null);
        TaskContext b = tasks.bind("1", "chat", "b", ChatIntent.WEATHER, TaskAction.QUERY, null, null, null);
        TaskContextSnapshotMapper mapper = mock(TaskContextSnapshotMapper.class);
        ChatContextSnapshotMapper chats = mock(ChatContextSnapshotMapper.class);
        ChatContextSnapshot first = ChatContextSnapshot.builder().chatId("chat").taskId(a.taskId()).coveredMessageId(10L).revision(2L).summaryJson("A").build();
        ChatContextSnapshot second = ChatContextSnapshot.builder().chatId("chat").taskId(b.taskId()).coveredMessageId(0L).revision(0L).summaryJson("").build();
        when(mapper.load(a.taskId())).thenReturn(first);
        when(mapper.load(b.taskId())).thenReturn(second);
        ContextSnapshotStore store = new ContextSnapshotStore(chats, mapper);
        assertThat(store.loadTask(a).getSummaryJson()).isEqualTo("A");
        assertThat(store.loadTask(b).getSummaryJson()).isEmpty();
        when(mapper.advance(eq(a.taskId()), eq(10L), eq(2L), eq(20L), anyString())).thenReturn(1, 0);
        assertThat(store.advance(first, 20, ConversationSummary.empty()).getTaskId()).isEqualTo(a.taskId());
        store.invalidate("chat");
        assertThatThrownBy(() -> store.advance(first, 20, ConversationSummary.empty())).isInstanceOf(ContextLimitException.class);
        verify(chats, never()).advance(anyString(), anyLong(), anyLong(), anyLong(), anyString());
        verify(mapper).invalidate("chat");
    }

    /** 旧缓存不能恢复新参数，隔离不推进状态版本，允许原临界段回填已经返回的真实结果。 */
    @Test
    void staleCacheAndQuarantineDoNotCorruptStateVersion() {
        TaskContext order = database.quote("1", "chat", "quote");
        ChatTask prior = get(order);
        String old = database.cache.get(RedisKeyConstants.chatTaskStateKey(order.taskId()));
        Map<String, String> changed = new LinkedHashMap<>(prior.state());
        changed.put("END_ADDRESS", "北门");
        tasks.commitOrder(order, prior, changed, null);
        database.cache.put(RedisKeyConstants.chatTaskStateKey(order.taskId()), old);
        assertThat(get(order).state()).containsEntry("END_ADDRESS", "北门").doesNotContainKey("EST_DISTANCE_KM");
        assertThatThrownBy(() -> tasks.commitOrder(order, prior, changed, null)).isInstanceOf(MailboxException.class);
        ChatTask current = get(order);
        tasks.requestFinished("1", "chat", order.taskId(), ChatMailboxStore.Status.INTERRUPTED, true);
        assertThat(get(order).revision()).isEqualTo(current.revision());
        assertThatThrownBy(() -> tasks.bind("1", "chat", "next", ChatIntent.ORDER, TaskAction.CONTINUE, order.taskId(), null, null))
                .isInstanceOf(MailboxException.class);
        changed.put("START_ADDRESS", "东门");
        tasks.commitOrder(order, current, changed, null);
        assertThat(get(order).state()).containsEntry("START_ADDRESS", "东门");
        tasks.settled("1", "chat", order.taskId());
        assertThat(get(order).quarantined()).isFalse();
    }
}
