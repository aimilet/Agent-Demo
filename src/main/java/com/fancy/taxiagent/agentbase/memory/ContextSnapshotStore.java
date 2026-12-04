/** 摘要存储：用条件更新防止旧任务覆盖新游标，清空历史时递增版本而不重置租约。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import com.fancy.taxiagent.mapper.ChatContextSnapshotMapper;
import com.fancy.taxiagent.mapper.TaskContextSnapshotMapper;
import com.fancy.taxiagent.agentbase.task.TaskContext;
import org.springframework.stereotype.Service;

@Service
public class ContextSnapshotStore {
    private final ChatContextSnapshotMapper mapper;
    private final TaskContextSnapshotMapper taskMapper;

    public ContextSnapshotStore(ChatContextSnapshotMapper mapper, TaskContextSnapshotMapper taskMapper) {
        this.mapper = mapper;
        this.taskMapper = taskMapper;
    }

    /** 专家只读取本任务的摘要；原会话快照仍用于聊天日志批次分配锁。 */
    public ChatContextSnapshot loadTask(TaskContext context) {
        ChatContextSnapshot snapshot = taskMapper.load(context.taskId());
        if (snapshot == null) {
            taskMapper.initialize(context.taskId(), context.chatId());
            snapshot = taskMapper.load(context.taskId());
        }
        if (snapshot == null || !context.chatId().equals(snapshot.getChatId()) || !context.taskId().equals(snapshot.getTaskId()))
            throw new IllegalStateException("任务上下文快照缺失或归属不一致");
        return snapshot;
    }

    public ChatContextSnapshot load(String chatId) {
        if (chatId == null || chatId.isBlank() || chatId.length() > 36) {
            throw new IllegalArgumentException("会话 ID 非法");
        }
        ChatContextSnapshot snapshot = mapper.selectById(chatId);
        if (snapshot == null) {
            mapper.initialize(chatId);
            snapshot = mapper.selectById(chatId);
        }
        if (snapshot == null) {
            throw new IllegalStateException("无法初始化会话上下文快照，请检查数据迁移");
        }
        return snapshot;
    }

    /** 清空与检查点都先锁邮箱所有者、任务行，再锁聊天批次，避免形成反向等待。 */
    public void lockTasksForClear(String chatId) {
        if (chatId == null || !chatId.matches("[A-Za-z0-9_-]{1,36}")) throw new IllegalArgumentException("会话 ID 非法");
        taskMapper.lockMailboxForClear(chatId);
        taskMapper.lockTasksForClear(chatId);
    }

    /** 未压缩完的批次绝不推进游标；并发冲突交给调用方重新读取权威历史。 */
    public ChatContextSnapshot advance(ChatContextSnapshot expected, long nextCursor, ConversationSummary summary) {
        if (nextCursor <= expected.getCoveredMessageId()) {
            throw new IllegalArgumentException("摘要覆盖游标必须向前推进");
        }
        int changed = expected.getTaskId() == null
                ? mapper.advance(expected.getChatId(), expected.getCoveredMessageId(), expected.getRevision(), nextCursor, summary.json())
                : taskMapper.advance(expected.getTaskId(), expected.getCoveredMessageId(), expected.getRevision(), nextCursor, summary.json());
        if (changed != 1) {
            throw new ContextLimitException("会话上下文同时发生更新，请重试本次请求。");
        }
        return ChatContextSnapshot.builder().chatId(expected.getChatId()).taskId(expected.getTaskId()).coveredMessageId(nextCursor)
                .summaryJson(summary.json()).revision(expected.getRevision() + 1).build();
    }

    public void invalidate(String chatId) {
        mapper.invalidate(chatId);
        taskMapper.invalidate(chatId);
    }
}
