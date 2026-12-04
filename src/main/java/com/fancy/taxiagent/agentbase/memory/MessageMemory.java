/** 会话历史入口：协调窗口读取和租约回填，权威事务提交后再发布缓存与偏好整理事件。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.agentbase.chatinfo.ChatManager;
import com.fancy.taxiagent.config.ChatContextProperties;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.LinkedHashMap;

@Service
public class MessageMemory {

    private static final Duration FOCUS_CHAT_TTL = Duration.ofHours(24);
    private static final Duration NON_FOCUS_CHAT_TTL = Duration.ofMinutes(30);

    // Key: userId, Value: current chatId
    private final Map<String, String> userCurrentChat = new LinkedHashMap<>(16, 0.75f, true);

    private final HeapMemory heapMemory;
    private final RedisMemory redisMemory;
    private final MysqlMemory mysqlMemory;
    private final ChatManager chatManager;
    private final ToolResultView toolResultView;
    private final ChatContextProperties properties;
    private final ApplicationEventPublisher events;

    public MessageMemory(HeapMemory heapMemory, RedisMemory redisMemory, MysqlMemory mysqlMemory, ChatManager chatManager,
            ToolResultView toolResultView, ChatContextProperties properties, ApplicationEventPublisher events) {
        this.heapMemory = heapMemory;
        this.redisMemory = redisMemory;
        this.mysqlMemory = mysqlMemory;
        this.chatManager = chatManager;
        this.toolResultView = toolResultView;
        this.properties = properties;
        this.events = events;
    }

    /**
     * 获取当前 chatId 的最近 lastN 条上下文（按时间正序）。
     */
    public List<Message> get(String userId, String chatId, int lastN) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId不能为空");
        }
        if (chatId == null || chatId.isBlank()) {
            throw new IllegalArgumentException("chatId不能为空");
        }
        if (lastN <= 0) {
            return List.of();
        }

        switchFocusChatIfNeeded(userId, chatId);

        Optional<List<Message>> cached = heapMemory.get(chatId, lastN);
        if (cached.isPresent()) {
            return cached.get();
        }

        // 取租约：必须在任何"耗时读取"之前捕获版本号。
        // 若读 L2/MySQL 期间有 save 落库，版本号会变化，本次回填随即被拒绝。
        long heapLease = heapMemory.currentVersion(chatId);
        long redisLease = redisMemory.currentVersion(chatId);

        List<Message> redisLastN = redisMemory.getLastN(chatId, lastN);
        // Redis 可能也是一次较小窗口的回填；不足 lastN 时必须向数据库补齐。
        if (redisLastN.size() >= lastN) {
            fillHeapWithLease(chatId, redisLastN, heapLease, false);
            return redisLastN;
        }

        List<Message> mysqlLastN = mysqlMemory.getLastN(chatId, lastN);
        if (!mysqlLastN.isEmpty()) {
            // 持租约回填：宁可放弃回填（下次再查一次 DB），也不覆盖掉并发写入的新消息
            fillRedisWithLease(chatId, mysqlLastN, redisLease);
        }
        fillHeapWithLease(chatId, mysqlLastN, heapLease, mysqlLastN.size() < lastN);
        return mysqlLastN;
    }

    /**
     * 保存新消息；参与外层检查点事务时，L1/L2 与偏好事件必须等权威记录提交。
     */
    public List<Message> save(String userId, String chatId, List<Message> newMessages) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId不能为空");
        }
        if (chatId == null || chatId.isBlank()) {
            throw new IllegalArgumentException("chatId不能为空");
        }
        if (newMessages == null || newMessages.isEmpty()) {
            return List.of();
        }

        switchFocusChatIfNeeded(userId, chatId);

        List<Message> modelMessages = toolResultView.normalize(newMessages);
        // 权威记录先落库，避免缓存提供数据库中并不存在的历史。
        List<Message> saved = mysqlMemory.append(userId, chatId, modelMessages);
        chatManager.updateChatTime(chatId);
        afterCommit(() -> {
            if (!saved.isEmpty()) {
                events.publishEvent(new HistoryPersisted(userId, chatId, HistorySource.id(saved.getLast())));
            }
            heapMemory.append(chatId, saved);
            // 已提交批次按消息 ID 检查追加顺序，租约递增使在途旧回填失效。
            redisMemory.append(chatId, saved, FOCUS_CHAT_TTL);
            redisMemory.expire(chatId, FOCUS_CHAT_TTL);
        });
        return saved;
    }

    /** 外层事务回滚时不发布缓存或后台工作；没有外层事务时，append 已经提交，立即执行。 */
    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { action.run(); }
            });
        } else {
            action.run();
        }
    }

    /** 模型历史按摘要覆盖游标分页读 MySQL，不复用未知完整性的尾部缓存。 */
    public List<Message> getPageAfter(String userId, String chatId, long cursor, int limit) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId不能为空");
        }
        switchFocusChatIfNeeded(userId, chatId);
        return mysqlMemory.getPageAfter(chatId, cursor, limit);
    }

    public void requireOwner(String userId, String chatId) {
        mysqlMemory.requireOwner(userId, chatId);
    }

    public void requireAccess(String userId, String chatId, boolean allowMissing) {
        mysqlMemory.requireAccess(userId, chatId, allowMissing);
    }
    /**
     * 获取当前 chatId 下所有 UserMessage（按时间正序）。
     */
    public List<UserMessage> getUserMessage(String userId, String chatId) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId不能为空");
        }
        if (chatId == null || chatId.isBlank()) {
            throw new IllegalArgumentException("chatId不能为空");
        }

        switchFocusChatIfNeeded(userId, chatId);

        List<UserMessage> userMessages = new ArrayList<>();
        for (Message message : getAll(userId, chatId)) {
            if (message instanceof UserMessage userMessage) {
                userMessages.add(userMessage);
            }
        }
        return Collections.unmodifiableList(userMessages);
    }

    /** 从完整快照读取全部历史；不将 Redis 中未知完整性的尾部窗口当作完整记录。 */
    public List<Message> getAll(String userId, String chatId) {
        if (userId == null || userId.isBlank() || chatId == null || chatId.isBlank()) {
            throw new IllegalArgumentException("用户和会话不能为空");
        }
        switchFocusChatIfNeeded(userId, chatId);
        Optional<List<Message>> cached = heapMemory.getComplete(chatId);
        if (cached.isPresent()) {
            return cached.get();
        }
        long heapLease = heapMemory.currentVersion(chatId);
        long redisLease = redisMemory.currentVersion(chatId);
        List<Message> all = mysqlMemory.getAll(chatId);
        if (!all.isEmpty()) {
            fillRedisWithLease(chatId, all, redisLease);
        }
        fillHeapWithLease(chatId, all, heapLease, true);
        return all;
    }

    public void clearChat(String chatId) {
        if (chatId == null || chatId.isBlank()) {
            return;
        }
        heapMemory.clear(chatId);
        redisMemory.clear(chatId);
        mysqlMemory.clear(chatId);
    }

    /**
     * 持租约回填 L2（Redis）
     *
     * @param leaseVersion 读 MySQL 快照之前捕获的版本号
     */
    private void fillRedisWithLease(String chatId, List<Message> messages, long leaseVersion) {
        if (redisMemory.overwriteIfLeaseValid(chatId, messages, leaseVersion)) {
            redisMemory.expire(chatId, FOCUS_CHAT_TTL);
        }
    }

    /**
     * 持租约回填 L1（堆）
     * <p>
     * L1 是优先读取的层，若在此处覆盖掉并发 save 刚追加的消息，
     * 后续读取会被脏 L1 短路，L2 修得再好也救不回来 —— 故 L1 同样必须校验租约。
     * <p>
     * 租约失效时保留并发追加的条目；条目的完整性标志会阻止不充分的窗口命中。
     *
     * @param leaseVersion 任何耗时读取之前捕获的 L1 版本号
     */
    private void fillHeapWithLease(String chatId, List<Message> messages, long leaseVersion, boolean complete) {
        heapMemory.overwriteIfVersionMatch(chatId, messages, leaseVersion, complete);
    }

    private void switchFocusChatIfNeeded(String userId, String newChatId) {
        String prevChatId;
        synchronized (userCurrentChat) {
            prevChatId = userCurrentChat.put(userId, newChatId);
            while (userCurrentChat.size() > properties.getHeapMaxChats()) {
                var iterator = userCurrentChat.keySet().iterator();
                iterator.next();
                iterator.remove();
            }
        }
        if (prevChatId == null || prevChatId.equals(newChatId)) {
            redisMemory.expire(newChatId, FOCUS_CHAT_TTL);
            return;
        }

        // 用户切换对话：清 L1，L2 设置短过期，锁住之前对话
        heapMemory.clear(prevChatId);
        redisMemory.expire(prevChatId, NON_FOCUS_CHAT_TTL);
        redisMemory.expire(newChatId, FOCUS_CHAT_TTL);
        chatManager.lockChat(prevChatId);
    }

}
