/** 后台偏好工作器：合并会话任务，分页读取已落库证据，持久化待办保证饱和和重启后能继续。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.config.ChatMemoryProperties;
import com.fancy.taxiagent.domain.entity.ChatMemoryCursor;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

@Component
@Slf4j
public class PreferenceMemoryWorker {
    private record Key(String userId, String chatId) {}
    private static final class Pending {
        private final AtomicLong requested;
        private Pending(long requested) {
            this.requested = new AtomicLong(requested);
        }
    }
    private final ConcurrentHashMap<Key, Pending> pending = new ConcurrentHashMap<>();
    private final ChatMemoryProperties properties;
    private final MysqlMemory mysql;
    private final PreferenceStore store;
    private final PreferenceExtractor extractor;
    private final ExecutorService executor;
    private final ScheduledExecutorService scheduler;

    public PreferenceMemoryWorker(ChatMemoryProperties properties, MysqlMemory mysql, PreferenceStore store,
            PreferenceExtractor extractor, @Qualifier("preferenceMemoryExecutor") ExecutorService executor,
            @Qualifier("preferenceMemoryScheduler") ScheduledExecutorService scheduler) {
        this.properties = properties;
        this.mysql = mysql;
        this.store = store;
        this.extractor = extractor;
        this.executor = executor;
        this.scheduler = scheduler;
    }

    /** 开启记忆后定时重读待办，恢复入队前中断或被饱和队列拒绝的任务。 */
    @PostConstruct
    public void start() {
        if (properties.isEnabled()) {
            scheduler.scheduleWithFixedDelay(this::pollPending, properties.getPollIntervalSeconds(),
                    properties.getPollIntervalSeconds(), TimeUnit.SECONDS);
        }
    }

    /** 事件来自已提交的消息与待办事务；主请求只入队，模型整理始终在独立工作线程内。 */
    @EventListener
    public void historyPersisted(HistoryPersisted event) {
        if (!properties.isEnabled()) {
            return;
        }
        enqueue(event);
    }

    /** 只读取持久化待办，重新认领被饱和队列拒绝或进程中断的工作。 */
    public void pollPending() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            for (ChatMemoryCursor cursor : store.pending(properties.getQueueCapacity())) {
                enqueue(new HistoryPersisted(cursor.getUserId(), cursor.getChatId(), cursor.getPendingMessageId()));
            }
        } catch (RuntimeException e) {
            log.warn("查询偏好整理待办失败: cause={}", e.getClass().getSimpleName());
        }
    }

    /** 同一用户会话仅保留一个排队任务，将新的消息边界合并到已有任务。 */
    private void enqueue(HistoryPersisted event) {
        Key key = new Key(event.userId(), event.chatId());
        pending.compute(key, (ignored, existing) -> {
            if (existing != null) {
                existing.requested.accumulateAndGet(event.throughMessageId(), Math::max);
                return existing;
            }
            Pending task = new Pending(event.throughMessageId());
            return submit(key, task) ? task : null;
        });
    }

    /** 队列拒绝时保留数据库待办，调用线程不会代替后台执行整理。 */
    private boolean submit(Key key, Pending task) {
        try {
            executor.execute(() -> process(key, task));
            return true;
        } catch (RejectedExecutionException e) {
            // 持久化待办仍在，下一次轮询继续；禁止 CallerRunsPolicy 阻塞主请求。
            log.debug("偏好整理队列已满，保留持久化待办");
            return false;
        }
    }

    /** 每个任务最多处理若干页，随后排到队尾，避免一个长会话占住所有工作线程。 */
    private void process(Key key, Pending task) {
        long processed = -1;
        boolean canContinue = true;
        try {
            ChatMemoryCursor cursor = store.cursor(key.userId(), key.chatId());
            processed = cursor.getProcessedMessageId();
            for (int batch = 0; batch < properties.getMaxBatchesPerTask()
                    && processed < task.requested.get(); batch++) {
                List<org.springframework.ai.chat.messages.Message> records = mysql.getUserPageAfter(
                        key.userId(), key.chatId(), processed, properties.getBatchMessages());
                if (records.isEmpty()) {
                    canContinue = false;
                    break;
                }
                long next = HistorySource.id(records.getLast());
                if (next <= processed) {
                    throw new IllegalStateException("偏好来源游标未推进");
                }
                var changes = extractor.extract(key.userId(), key.chatId(), records);
                if (!store.commit(cursor, next, changes)) {
                    cursor = store.cursor(key.userId(), key.chatId());
                    processed = cursor.getProcessedMessageId();
                    continue;
                }
                cursor = ChatMemoryCursor.builder().chatId(key.chatId()).userId(key.userId())
                        .processedMessageId(next).revision(cursor.getRevision() + 1).build();
                processed = next;
            }
        } catch (RuntimeException e) {
            canContinue = false;
            log.warn("后台偏好整理失败，保留持久化待办: cause={}", e.getClass().getSimpleName());
        } finally {
            final long completed = processed;
            final boolean resubmit = canContinue;
            pending.compute(key, (ignored, current) -> {
                if (current != task) {
                    return current;
                }
                if (resubmit && task.requested.get() > completed && submit(key, task)) {
                    return task;
                }
                return null;
            });
        }
    }
}
