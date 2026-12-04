/** 缓存容量回归测试：验证尾部裁剪、LRU 淘汰、失效租约和大型原文的数据库回查。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.domain.entity.ChatToolResponse;
import com.fancy.taxiagent.mapper.ChatToolResponseMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryCapacityTest {
    /** 落库后的读取已回填本批时，追加应失效而非复制同一 ID。 */
    @Test
    void concurrentDatabaseRefillCannotDuplicateCommittedBatch() {
        var heap = new HeapMemory(ContextMemoryFixtures.properties());
        var saved = HistorySource.withId(new UserMessage("同一条消息"), 10);
        heap.overwriteIfVersionMatch("chat", List.of(saved), heap.currentVersion("chat"), true);
        heap.append("chat", List.of(saved));
        assertThat(heap.get("chat", 1)).isEmpty();
    }
    /** 缓存被淘汰后，旧租约不能在缺失条目上重新变成有效。 */
    @Test
    void heapTrimsWindowsAndInvalidatesLeaseAcrossEviction() {
        var properties = ContextMemoryFixtures.properties();
        properties.setHeapMaxChats(1);
        properties.setHistoryCacheMessages(2);
        var heap = new HeapMemory(properties);
        long oldLease = heap.currentVersion("a");
        heap.append("a", List.of(new UserMessage("1"), new UserMessage("2"), new UserMessage("3")));
        assertThat(heap.getAll("a")).hasSize(2);
        assertThat(heap.get("a", 3)).isEmpty();
        heap.append("b", List.of(new UserMessage("4")));
        assertThat(heap.getAll("a")).isEmpty();
        assertThat(heap.overwriteIfVersionMatch("a", List.of(new UserMessage("旧快照")), oldLease, true)).isFalse();
    }

    /** 大原文不会驻留 L1/L2，LRU 淘汰后的结果仍按会话查数据库。 */
    @SuppressWarnings("unchecked")
    @Test
    void largeAndEvictedToolResultsComeFromDatabase() {
        var properties = ContextMemoryFixtures.properties();
        properties.setToolCacheEntries(1);
        properties.setToolCacheEntryMaxChars(100);
        var redis = mock(StringRedisTemplate.class);
        var values = (ValueOperations<String, String>) mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var mapper = mock(ChatToolResponseMapper.class);
        var memory = new ToolResponseMemory(redis, mapper, properties, mock(com.fancy.taxiagent.agentbase.task.ChatTaskStore.class));
        memory.save("a", ContextMemoryFixtures.task("chat"), "结果A");
        memory.save("b", ContextMemoryFixtures.task("chat"), "结果B");
        when(mapper.selectOne(any())).thenReturn(ChatToolResponse.builder().response("数据库结果A").build());
        assertThat(memory.get("a", ContextMemoryFixtures.task("chat"))).isEqualTo("数据库结果A");
        verify(mapper).selectOne(any());
        String large = "原文".repeat(100);
        memory.save("large", ContextMemoryFixtures.task("chat"), large);
        verify(values, never()).set(anyString(), eq(large), any(java.time.Duration.class));
    }
}
