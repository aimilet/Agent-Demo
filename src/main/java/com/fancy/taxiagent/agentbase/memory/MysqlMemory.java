/** MySQL 权威历史：事务追加并返回消息 ID，分页读取为摘要和偏好记忆提供可靠来源。 */
package com.fancy.taxiagent.agentbase.memory;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fancy.taxiagent.domain.entity.ChatMessage;
import com.fancy.taxiagent.mapper.ChatMessageMapper;
import org.springframework.ai.chat.messages.Message;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.context.ApplicationEventPublisher;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@Component
public class MysqlMemory {

    private final ChatMessageMapper chatMessageMapper;
    private final MessageParser messageParser;
    private final ContextSnapshotStore snapshots;
    private final ApplicationEventPublisher events;
    private final PreferenceStore preferences;

    public MysqlMemory(ChatMessageMapper chatMessageMapper, MessageParser messageParser,
            ContextSnapshotStore snapshots, ApplicationEventPublisher events, PreferenceStore preferences) {
        this.chatMessageMapper = chatMessageMapper;
        this.messageParser = messageParser;
        this.snapshots = snapshots;
        this.events = events;
        this.preferences = preferences;
    }

    public List<Message> getLastN(String chatId, int lastN) {
        if (chatId == null || lastN <= 0) {
            return List.of();
        }
        List<ChatMessage> rows = chatMessageMapper.selectList(
                new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getChatId, chatId)
                        .orderByDesc(ChatMessage::getId)
                        .last("limit " + lastN)
        );
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<Message> desc = new ArrayList<>(rows.size());
        for (ChatMessage row : rows) {
            if (row == null || row.getMessageText() == null || row.getMessageText().isBlank()) {
                continue;
            }
            Message msg = messageParser.unparse(row.getMessageText());
            if (msg != null) {
                desc.add(HistorySource.withId(msg, row.getId()));
            }
        }
        Collections.reverse(desc);
        return desc;
    }

    public List<Message> getAll(String chatId) {
        if (chatId == null) {
            return List.of();
        }
        List<ChatMessage> rows = chatMessageMapper.selectList(
                new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getChatId, chatId)
                        .orderByAsc(ChatMessage::getId)
        );
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<Message> result = new ArrayList<>(rows.size());
        for (ChatMessage row : rows) {
            if (row == null || row.getMessageText() == null || row.getMessageText().isBlank()) {
                continue;
            }
            Message msg = messageParser.unparse(row.getMessageText());
            if (msg != null) {
                result.add(HistorySource.withId(msg, row.getId()));
            }
        }
        return result;
    }

    /** 消息与偏好待办一起提交，提交后即使进程在入队前中断，轮询也能继续提取。 */
    @Transactional
    public List<Message> append(String userId, String chatId, List<Message> messages) {
        if (chatId == null || messages == null || messages.isEmpty()) {
            return List.of();
        }
        requireOwner(userId, chatId);
        snapshots.load(chatId);
        if (chatMessageMapper.lockAppend(chatId) == null) {
            throw new IllegalStateException("未取得会话历史写入锁");
        }
        List<Message> saved = new ArrayList<>();
        for (Message message : messages) {
            if (message == null) {
                continue;
            }
            String json = messageParser.parse(message);
            if (json == null || json.isBlank()) {
                continue;
            }
            ChatMessage row = ChatMessage.builder()
                    .chatId(chatId)
                    .messageText(json)
                    .build();
            chatMessageMapper.insert(row);
            if (row.getId() == null || row.getId() <= 0) {
                throw new IllegalStateException("消息持久化未返回有效 ID");
            }
            saved.add(HistorySource.withId(message, row.getId()));
        }
        if (!saved.isEmpty()) {
            preferences.markPending(new HistoryPersisted(userId, chatId, HistorySource.id(saved.getLast())));
        }
        return List.copyOf(saved);
    }

    /** SQL 使用绑定参数，页长和游标检查后才能进入 mapper。 */
    public List<Message> getPageAfter(String chatId, long cursor, int limit) {
        validatePage(chatId, cursor, limit);
        return deserialize(chatMessageMapper.readPage(chatId, cursor, limit));
    }

    /** 后台提取再按数据库会话所有者限定范围，不能仅信任缓存里的用户信息。 */
    public List<Message> getUserPageAfter(String userId, String chatId, long cursor, int limit) {
        validatePage(chatId, cursor, limit);
        if (userId == null || !userId.matches("[0-9]{1,19}")) {
            throw new IllegalArgumentException("用户 ID 格式非法");
        }
        return deserialize(chatMessageMapper.readUserPage(userId, chatId, cursor, limit));
    }

    /** 新摘要读取必须先检查数据库会话所有者，不能仅凭客户端提供的 chatId 查询。 */
    public void requireOwner(String userId, String chatId) {
        requireAccess(userId, chatId, false);
    }

    /** 路由入口允许尚未创建的新会话，但已存在会话必须属于当前用户。 */
    public void requireAccess(String userId, String chatId, boolean allowMissing) {
        validatePage(chatId, 0, 1);
        if (userId == null || !userId.matches("[0-9]{1,19}")) {
            throw new IllegalArgumentException("用户 ID 格式非法");
        }
        List<String> owners = chatMessageMapper.owners(chatId);
        if (allowMissing && owners != null && owners.isEmpty()) {
            return;
        }
        if (owners == null || owners.size() != 1 || !userId.equals(owners.getFirst())) {
            throw new IllegalArgumentException("当前用户无权读取该会话上下文");
        }
    }

    private void validatePage(String chatId, long cursor, int limit) {
        if (chatId == null || !chatId.matches("[A-Za-z0-9_-]{1,36}") || cursor < 0 || limit < 1 || limit > 2000) {
            throw new IllegalArgumentException("历史分页参数非法");
        }
    }

    private List<Message> deserialize(List<ChatMessage> rows) {
        if (rows == null) {
            return List.of();
        }
        List<Message> result = new ArrayList<>();
        for (ChatMessage row : rows) {
            Message message = messageParser.unparse(row.getMessageText());
            result.add(HistorySource.withId(message, row.getId()));
        }
        return List.copyOf(result);
    }

    @Transactional
    public void clear(String chatId) {
        if (chatId == null) {
            return;
        }
        snapshots.lockTasksForClear(chatId);
        snapshots.load(chatId);
        chatMessageMapper.lockAppend(chatId);
        chatMessageMapper.delete(new LambdaQueryWrapper<ChatMessage>().eq(ChatMessage::getChatId, chatId));
        snapshots.invalidate(chatId);
        events.publishEvent(new HistoryCleared(chatId));
    }
}
