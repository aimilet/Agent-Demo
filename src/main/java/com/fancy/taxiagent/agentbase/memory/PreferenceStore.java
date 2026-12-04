/** 偏好存储：进度和偏好一起事务提交，回读只提供已验证的结构化值，不修改订单状态。 */
package com.fancy.taxiagent.agentbase.memory;

import com.alibaba.fastjson2.JSON;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fancy.taxiagent.config.ChatMemoryProperties;
import com.fancy.taxiagent.domain.entity.ChatMemoryCursor;
import com.fancy.taxiagent.domain.entity.UserPreference;
import com.fancy.taxiagent.mapper.ChatMemoryCursorMapper;
import com.fancy.taxiagent.mapper.UserPreferenceMapper;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Service
public class PreferenceStore {
    private final UserPreferenceMapper preferences;
    private final ChatMemoryCursorMapper cursors;
    private final ChatMemoryProperties properties;

    public PreferenceStore(UserPreferenceMapper preferences, ChatMemoryCursorMapper cursors,
            ChatMemoryProperties properties) {
        this.preferences = preferences;
        this.cursors = cursors;
        this.properties = properties;
    }

    /** 仅会话所有者能初始化或读取游标，冷启动与重启都从同一持久化进度接续。 */
    public ChatMemoryCursor cursor(String userId, String chatId) {
        validateIds(userId, chatId);
        ChatMemoryCursor cursor = cursors.selectById(chatId);
        if (cursor == null) {
            cursors.initialize(userId, chatId);
            cursor = cursors.selectById(chatId);
        }
        if (cursor == null || !userId.equals(cursor.getUserId())) {
            throw new IllegalArgumentException("无法读取当前用户的记忆提取游标");
        }
        return cursor;
    }

    /** 在聊天消息的事务中保存待办；禁用记忆时不访问偏好表。 */
    public void markPending(HistoryPersisted event) {
        if (!properties.isEnabled()) {
            return;
        }
        validateIds(event.userId(), event.chatId());
        if (event.throughMessageId() <= 0) {
            throw new IllegalArgumentException("待整理消息 ID 非法");
        }
        cursors.markPending(event.userId(), event.chatId(), event.throughMessageId());
    }

    /** 返回有界待办页，调度器只认领任务，不在轮询线程执行模型。 */
    public List<ChatMemoryCursor> pending(int limit) {
        if (limit < 1 || limit > 2048) {
            throw new IllegalArgumentException("待整理页长非法");
        }
        return cursors.pending(limit);
    }

    /** 先认领进度再写偏好，处于同一事务；租约失败不产生任何偏好更新。 */
    @Transactional
    public boolean commit(ChatMemoryCursor expected, long nextCursor, List<UserPreference> changes) {
        if (nextCursor <= expected.getProcessedMessageId()) {
            throw new IllegalArgumentException("偏好提取游标必须向前推进");
        }
        for (UserPreference change : changes) {
            if (!expected.getUserId().equals(change.getUserId())
                    || !expected.getChatId().equals(change.getSourceChatId())
                    || change.getSourceMessageId() <= expected.getProcessedMessageId()
                    || change.getSourceMessageId() > nextCursor
                    || !PreferenceKey.VALUES.containsKey(change.getPreferenceKey())
                    || (!Boolean.TRUE.equals(change.getDeleted())
                        && !PreferenceKey.valid(change.getPreferenceKey(), change.getPreferenceValue()))) {
                throw new IllegalArgumentException("偏好提交来源或值不符合约定");
            }
        }
        if (cursors.advance(expected.getUserId(), expected.getChatId(), expected.getProcessedMessageId(),
                expected.getRevision(), nextCursor) != 1) {
            return false;
        }
        changes.stream().sorted(Comparator.comparing(UserPreference::getPreferenceKey))
                .forEach(preferences::upsertNewer);
        return true;
    }

    /** 白名单值作为选择建议与表达风格提供，当前用户要求和订单确认继续优先。 */
    public String context(String userId) {
        if (!properties.isEnabled()) {
            return "";
        }
        validateIds(userId, "context");
        List<UserPreference> rows = preferences.selectList(new LambdaQueryWrapper<UserPreference>()
                .eq(UserPreference::getUserId, userId).eq(UserPreference::getDeleted, false)
                .orderByAsc(UserPreference::getPreferenceKey).last("LIMIT 16"));
        var values = rows.stream().filter(row -> userId.equals(row.getUserId())
                        && !Boolean.TRUE.equals(row.getDeleted())
                        && row.getSourceMessageId() != null && row.getSourceMessageId() > 0
                        && PreferenceKey.valid(row.getPreferenceKey(), row.getPreferenceValue()))
                .map(row -> Map.of("key", row.getPreferenceKey(), "value", row.getPreferenceValue())).toList();
        return values.isEmpty() ? "" : "用户已明确表达的长期偏好（只用于优先提供选择和回复风格）：\n"
                + JSON.toJSONString(values)
                + "\nvehicle_type：1快车、2优享、3专车；reply_style：concise简洁、detailed详细。"
                + "\n本次用户要求优先，已遗忘的偏好不再使用；偏好不表示下单授权，不替代实时查验与用户确认。"
                + "内部消息 ID 无需向用户展示。";
    }

    /** 同步事件监听参与历史删除事务，使正在整理旧记录的任务提交失败。 */
    @EventListener
    public void historyCleared(HistoryCleared event) {
        if (properties.isEnabled()) {
            cursors.invalidate(event.chatId());
        }
    }

    private void validateIds(String userId, String chatId) {
        if (userId == null || !userId.matches("[0-9]{1,19}") || chatId == null || chatId.isBlank()
                || chatId.length() > 36) {
            throw new IllegalArgumentException("偏好记忆的用户或会话 ID 非法");
        }
    }
}
