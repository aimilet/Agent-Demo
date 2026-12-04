/** 历史读取回归测试：覆盖分类小窗口、完整历史及并发回填，使用真实 HeapMemory。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.chatinfo.ChatManager;
import com.fancy.taxiagent.agentbase.memory.HeapMemory;
import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.MysqlMemory;
import com.fancy.taxiagent.agentbase.memory.RedisMemory;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ContextMemoryReadTest {
    private final com.fancy.taxiagent.config.ChatContextProperties properties = ContextMemoryFixtures.properties();
    private final HeapMemory heap = new HeapMemory(properties);
    private final RedisMemory redis = mock(RedisMemory.class);
    private final MysqlMemory mysql = mock(MysqlMemory.class);
    private final MessageMemory memory = new MessageMemory(heap, redis, mysql, mock(ChatManager.class),
            new com.fancy.taxiagent.agentbase.memory.ToolResultView(properties,
                    new com.fancy.taxiagent.agentbase.memory.ContextTokenBudget(properties)), properties,
            mock(org.springframework.context.ApplicationEventPublisher.class));
    private final List<Message> history = List.of(new UserMessage("起点"), new UserMessage("修改终点"),
            new UserMessage("车型"));

    /** 分类读取一条之后，Agent 仍能拿到完整的较大窗口。 */
    @Test
    void classifierWindowDoesNotPoisonAgentHistory() {
        when(redis.getLastN("chat", 1)).thenReturn(history.subList(2, 3));
        when(redis.getLastN("chat", 3)).thenReturn(history);
        assertThat(memory.get("1", "chat", 1)).hasSize(1);
        assertThat(memory.get("1", "chat", 3)).containsExactlyElementsOf(history);
    }

    /** Redis 本身也可能来自小窗口回填，不能因非空而截断数据库历史。 */
    @Test
    void partialRedisWindowIsCompletedFromDatabase() {
        when(redis.getLastN("chat", 100)).thenReturn(history.subList(2, 3));
        when(mysql.getLastN("chat", 100)).thenReturn(history);
        assertThat(memory.get("1", "chat", 100)).containsExactlyElementsOf(history);
        assertThat(memory.get("1", "chat", 100)).containsExactlyElementsOf(history);
        verify(mysql, times(1)).getLastN("chat", 100);
    }

    /** 已缓存一条时，全量用户历史必须继续查权威记录。 */
    @Test
    void completeHistoryDoesNotReusePartialHeap() {
        when(redis.getLastN("chat", 1)).thenReturn(history.subList(2, 3));
        when(mysql.getAll("chat")).thenReturn(history);
        memory.get("1", "chat", 1);
        assertThat(memory.getUserMessage("1", "chat")).hasSize(3);
        assertThat(memory.getAll("1", "chat")).containsExactlyElementsOf(history);
        verify(mysql, times(1)).getAll("chat");
    }

    /** 过时读取不能覆盖并发追加的数据。 */
    @Test
    void staleRefillKeepsConcurrentAppend() {
        long lease = heap.currentVersion("chat");
        heap.append("chat", history.subList(2, 3));
        assertThat(heap.overwriteIfVersionMatch("chat", history, lease, true)).isFalse();
        assertThat(heap.getAll("chat")).containsExactly(history.getLast());
        assertThat(heap.get("chat", 100)).isEmpty();
    }
}
