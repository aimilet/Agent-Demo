/** 后台工作器测试：验证静默入队、任务合并、持久化待办恢复、失败不推进和禁用配置。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.config.ChatMemoryProperties;
import com.fancy.taxiagent.domain.entity.ChatMemoryCursor;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryBackgroundTest {
    private final ChatMemoryProperties properties = new ChatMemoryProperties();
    private final MysqlMemory mysql = mock(MysqlMemory.class);
    private final PreferenceStore store = mock(PreferenceStore.class);
    private final PreferenceExtractor extractor = mock(PreferenceExtractor.class);
    private final ContextMemoryTestExecutor executor = new ContextMemoryTestExecutor();
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final PreferenceMemoryWorker worker = new PreferenceMemoryWorker(properties, mysql, store, extractor,
            executor, scheduler);

    private ChatMemoryCursor cursor(long processed, long requested) {
        return ChatMemoryCursor.builder().chatId("chat").userId("1").processedMessageId(processed)
                .pendingMessageId(requested).revision(0L).build();
    }

    /** 同会话消息合并为一个后台任务，调用方不会执行模型。 */
    @Test
    void coalescesSavedEventsAndRunsOnlyInWorker() {
        when(store.cursor("1", "chat")).thenReturn(cursor(0, 3));
        var records = List.of(HistorySource.withId(new UserMessage("以后默认快车"), 1),
                HistorySource.withId(new UserMessage("以后默认专车"), 3));
        when(mysql.getUserPageAfter("1", "chat", 0, 64)).thenReturn(records);
        when(store.commit(any(), eq(3L), anyList())).thenReturn(true);
        worker.historyPersisted(new HistoryPersisted("1", "chat", 1));
        worker.historyPersisted(new HistoryPersisted("1", "chat", 3));
        assertThat(executor.queued()).isEqualTo(1);
        verifyNoInteractions(extractor);
        executor.runNext();
        verify(extractor).extract("1", "chat", records);
        verify(store).commit(any(), eq(3L), anyList());
        assertThat(executor.queued()).isZero();
    }

    /** 被饱和队列拒绝的待办持久化，后续轮询和新工作器都能重新认领。 */
    @Test
    void saturatedQueueAndRestartResumeDurablePendingWork() {
        executor.reject = true;
        var event = new HistoryPersisted("1", "chat", 3);
        worker.historyPersisted(event);
        // 待办已在历史事务中提交，事件无需再进行一次数据库写入。
        verify(store, never()).markPending(any());
        assertThat(executor.queued()).isZero();
        verifyNoInteractions(extractor);
        when(store.pending(64)).thenReturn(List.of(cursor(0, 3)));
        when(store.cursor("1", "chat")).thenReturn(cursor(0, 3));
        var records = List.of(HistorySource.withId(new UserMessage("以后默认专车"), 3));
        when(mysql.getUserPageAfter("1", "chat", 0, 64)).thenReturn(records);
        when(store.commit(any(), eq(3L), anyList())).thenReturn(true);
        var afterRestart = new ContextMemoryTestExecutor();
        var restarted = new PreferenceMemoryWorker(properties, mysql, store, extractor, afterRestart, scheduler);
        restarted.pollPending();
        assertThat(afterRestart.queued()).isEqualTo(1);
        afterRestart.runNext();
        verify(extractor).extract("1", "chat", records);
    }

    /** 处理过程中来的新消息不会丢失，单任务页数上限让长会话回到队尾。 */
    @Test
    void eventDuringExtractionContinuesFromNewCursor() {
        properties.setMaxBatchesPerTask(1);
        AtomicReference<ChatMemoryCursor> state = new AtomicReference<>(cursor(0, 4));
        when(store.cursor("1", "chat")).thenAnswer(invocation -> state.get());
        var first = List.of(HistorySource.withId(new UserMessage("以后默认快车"), 2));
        var second = List.of(HistorySource.withId(new UserMessage("以后默认专车"), 4));
        when(mysql.getUserPageAfter("1", "chat", 0, 64)).thenReturn(first);
        when(mysql.getUserPageAfter("1", "chat", 2, 64)).thenReturn(second);
        when(extractor.extract("1", "chat", first)).thenAnswer(invocation -> {
            worker.historyPersisted(new HistoryPersisted("1", "chat", 4));
            return List.of();
        });
        when(store.commit(any(), anyLong(), anyList())).thenAnswer(invocation -> {
            state.set(cursor(invocation.getArgument(1), 4));
            return true;
        });
        worker.historyPersisted(new HistoryPersisted("1", "chat", 2));
        executor.runNext();
        assertThat(executor.queued()).isEqualTo(1);
        executor.runNext();
        verify(mysql).getUserPageAfter("1", "chat", 2, 64);
        assertThat(state.get().getProcessedMessageId()).isEqualTo(4);
        assertThat(executor.queued()).isZero();
    }

    /** 解析失败保留待办和旧游标，不能把未提取的来源当作已处理。 */
    @Test
    void extractionFailureDoesNotAdvanceCursor() {
        when(store.cursor("1", "chat")).thenReturn(cursor(0, 1));
        var records = List.of(HistorySource.withId(new UserMessage("以后默认快车"), 1));
        when(mysql.getUserPageAfter("1", "chat", 0, 64)).thenReturn(records);
        when(extractor.extract("1", "chat", records)).thenThrow(new ContextLimitException("模型解析失败"));
        worker.historyPersisted(new HistoryPersisted("1", "chat", 1));
        executor.runNext();
        verify(store, never()).commit(any(), anyLong(), anyList());
        assertThat(executor.queued()).isZero();
    }

    /** 关闭后台记忆后不访问提取存储，也不启动轮询。 */
    @Test
    void disabledMemoryDoesNotScheduleOrExtract() {
        properties.setEnabled(false);
        worker.start();
        worker.historyPersisted(new HistoryPersisted("1", "chat", 1));
        worker.pollPending();
        verifyNoInteractions(store, extractor, scheduler);
        assertThat(executor.queued()).isZero();
    }
}
