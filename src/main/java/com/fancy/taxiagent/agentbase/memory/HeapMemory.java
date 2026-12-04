/** 会话堆缓存：记录窗口完整性与写入版本，供 MessageMemory 安全回填历史。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.config.ChatContextProperties;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.LinkedHashMap;

/**
 * L1 堆内缓存
 * <p>
 * 使用有界 LRU 和不可变列表，短临界区内完成读取、追加和租约校验。
 * <p>
 * 每条目附带写入版本号，用于 Lease 令牌机制：回填缓存必须持有效租约，
 * 否则拒绝 —— 避免一个基于旧 MySQL 快照的读线程把并发追加的新消息覆盖掉。
 *
 * @see RedisMemory Redis 层对应的租约实现
 */
@Component
public class HeapMemory {

    /**
     * 缓存条目：消息列表 + 写入版本号
     */
    private record Entry(List<Message> messages, long version, boolean complete, long chars) {
    }

    private final Map<String, Entry> heapCache = new LinkedHashMap<>(16, 0.75f, true);
    private final ChatContextProperties properties;
    // 淘汰后也递增，避免缺失条目的版本归零而让旧租约重新生效。
    private long epoch;
    private long heapChars;

    public HeapMemory(ChatContextProperties properties) {
        this.properties = properties;
    }

    /** 只有窗口足够大或已确认完整时才命中，避免一次 get(1) 污染之后的 get(100)。 */
    public synchronized Optional<List<Message>> get(String chatId, int lastN) {
        Entry entry = heapCache.get(chatId);
        if (entry == null || (!entry.complete() && entry.messages().size() < lastN)) {
            return Optional.empty();
        }
        int from = Math.max(0, entry.messages().size() - lastN);
        return Optional.of(List.copyOf(entry.messages().subList(from, entry.messages().size())));
    }

    /** 全量读取不能复用一个只缓存了尾部窗口的条目。 */
    public synchronized Optional<List<Message>> getComplete(String chatId) {
        Entry entry = heapCache.get(chatId);
        return entry != null && entry.complete()
                ? Optional.of(List.copyOf(entry.messages())) : Optional.empty();
    }

    public synchronized List<Message> getAll(String chatId) {
        if (chatId == null) {
            return List.of();
        }
        Entry entry = heapCache.get(chatId);
        if (entry == null || entry.messages().isEmpty()) {
            return List.of();
        }
        return new ArrayList<>(entry.messages());
    }

    /**
     * 读取当前版本号（获取租约）
     */
    public synchronized long currentVersion(String chatId) {
        if (chatId == null) {
            return 0L;
        }
        Entry entry = heapCache.get(chatId);
        return entry == null ? epoch : entry.version();
    }

    /**
     * 追加消息并递增版本号（原子）
     */
    public synchronized void append(String chatId, List<Message> messages) {
        if (chatId == null || messages == null || messages.isEmpty()) {
            return;
        }
        Entry existing = heapCache.get(chatId);
        // DB 回填可能已包含本批，或较新批次先更新缓存；此时失效重读，不能重复/乱序追加。
        if (existing != null && !existing.messages().isEmpty()
                && HistorySource.id(messages.getFirst()) > 0
                && HistorySource.id(messages.getFirst()) <= HistorySource.id(existing.messages().getLast())) {
            heapChars -= existing.chars();
            heapCache.remove(chatId);
            epoch++;
            return;
        }
        List<Message> merged = new ArrayList<>(existing == null ? List.of() : existing.messages());
        merged.addAll(messages);
        putBounded(chatId, merged, existing != null && existing.complete());
    }

    /**
     * 持租约覆盖（Lease 令牌机制）
     * <p>
     * 仅当当前版本号仍等于 {@code expectedVersion} 时才替换，否则保持原值。
     * 校验与替换在同一临界区内完成。
     *
     * @param expectedVersion 读取快照前捕获的版本号
     * @return true = 覆盖成功；false = 租约已失效，放弃覆盖
     */
    public synchronized boolean overwriteIfVersionMatch(String chatId, List<Message> messages, long expectedVersion,
            boolean complete) {
        if (chatId == null || messages == null) {
            return false;
        }
        if (currentVersion(chatId) != expectedVersion) {
            return false;
        }
        putBounded(chatId, messages, complete);
        return true;
    }

    public synchronized void clear(String chatId) {
        if (chatId == null) {
            return;
        }
        Entry removed = heapCache.remove(chatId);
        if (removed != null) {
            heapChars -= removed.chars();
        }
        epoch++;
    }

    /** 淘汰尾部窗口和冷会话，只影响缓存；完整记录仍在 MySQL。 */
    private void putBounded(String chatId, List<Message> messages, boolean complete) {
        int from = Math.max(0, messages.size() - properties.getHistoryCacheMessages());
        long chars = messages.subList(from, messages.size()).stream().mapToLong(this::chars).sum();
        while (chars > properties.getHeapMaxChars() && from < messages.size()) {
            chars -= chars(messages.get(from++));
        }
        Entry previous = heapCache.put(chatId, new Entry(List.copyOf(messages.subList(from, messages.size())), ++epoch,
                complete && from == 0, chars));
        heapChars += chars - (previous == null ? 0 : previous.chars());
        while (heapCache.size() > properties.getHeapMaxChats() || heapChars > properties.getHeapMaxChars()) {
            var iterator = heapCache.entrySet().iterator();
            heapChars -= iterator.next().getValue().chars();
            iterator.remove();
            epoch++;
        }
    }

    /** 字符预算计入工具参数与结果，避免少量大消息占满堆空间。 */
    private long chars(Message message) {
        long length = message.getText() == null ? 0 : message.getText().length();
        if (message instanceof AssistantMessage assistant) {
            length += assistant.getToolCalls().stream().mapToLong(call -> call.arguments() == null
                    ? 0 : call.arguments().length()).sum();
        }
        if (message instanceof ToolResponseMessage response) {
            length += response.getResponses().stream().mapToLong(item -> item.responseData() == null
                    ? 0 : item.responseData().length()).sum();
        }
        return length;
    }
}
