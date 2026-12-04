/** 权威来源测试：验证插入和冷读共享 ID，以及记忆模型独立的预算和绝对超时。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.domain.entity.ChatMessage;
import com.fancy.taxiagent.mapper.ChatMessageMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemorySourceTest {
    /** 批次先取得会话锁，保存持久化待办，再返回带同一来源 ID 的消息与冷读数据。 */
    @Test
    void persistedAndReloadedMessagesShareAuthoritativeIds() {
        var mapper = mock(ChatMessageMapper.class);
        var snapshots = mock(ContextSnapshotStore.class);
        var preferences = mock(PreferenceStore.class);
        var parser = new MessageParser();
        List<ChatMessage> rows = new ArrayList<>();
        when(mapper.lockAppend("chat")).thenReturn("chat");
        when(mapper.owners("chat")).thenReturn(List.of("1"));
        when(mapper.insert(any(ChatMessage.class))).thenAnswer(invocation -> {
            ChatMessage row = invocation.getArgument(0);
            row.setId(rows.size() + 1L);
            rows.add(row);
            return 1;
        });
        var mysql = new MysqlMemory(mapper, parser, snapshots,
                mock(org.springframework.context.ApplicationEventPublisher.class), preferences);
        List<Message> saved = mysql.append("1", "chat",
                List.of(new UserMessage("以后优先快车"), new AssistantMessage("收到")));
        assertThat(saved).extracting(HistorySource::id).containsExactly(1L, 2L);
        when(mapper.readPage("chat", 0, 256)).thenReturn(rows);
        assertThat(mysql.getPageAfter("chat", 0, 256)).containsExactlyElementsOf(saved);
        var ordered = inOrder(mapper, preferences);
        ordered.verify(mapper).lockAppend("chat");
        ordered.verify(mapper, times(2)).insert(any(ChatMessage.class));
        ordered.verify(preferences).markPending(new HistoryPersisted("1", "chat", 2));
        assertThatThrownBy(() -> mysql.getPageAfter("chat", -1, 256)).isInstanceOf(IllegalArgumentException.class);
    }

    /** 待办保存失败向事务边界传播，不能返回成功消息后丢失后台整理工作。 */
    @Test
    void pendingWriteFailurePropagatesFromHistoryAppend() {
        var mapper = mock(ChatMessageMapper.class);
        var preferences = mock(PreferenceStore.class);
        when(mapper.owners("chat")).thenReturn(List.of("1"));
        when(mapper.lockAppend("chat")).thenReturn("chat");
        when(mapper.insert(any(ChatMessage.class))).thenAnswer(invocation -> {
            ((ChatMessage) invocation.getArgument(0)).setId(1L);
            return 1;
        });
        doThrow(new IllegalStateException("待办写入失败")).when(preferences).markPending(any());
        var mysql = new MysqlMemory(mapper, new MessageParser(), mock(ContextSnapshotStore.class),
                mock(org.springframework.context.ApplicationEventPublisher.class), preferences);
        assertThatThrownBy(() -> mysql.append("1", "chat", List.of(new UserMessage("以后默认快车"))))
                .isInstanceOf(IllegalStateException.class).hasMessage("待办写入失败");
    }

    /** 清空先锁任务再锁消息批次，避免和邮箱的任务检查点形成相反的行锁顺序。 */
    @Test
    void historyClearLocksTasksBeforeMessageBatchAndInvalidation() {
        var mapper = mock(ChatMessageMapper.class);
        var snapshots = mock(ContextSnapshotStore.class);
        var events = mock(org.springframework.context.ApplicationEventPublisher.class);
        var mysql = new MysqlMemory(mapper, new MessageParser(), snapshots, events, mock(PreferenceStore.class));
        mysql.clear("chat");
        var ordered = inOrder(snapshots, mapper, events);
        ordered.verify(snapshots).lockTasksForClear("chat");
        ordered.verify(snapshots).load("chat");
        ordered.verify(mapper).lockAppend("chat");
        ordered.verify(mapper).delete(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        ordered.verify(snapshots).invalidate("chat");
        ordered.verify(events).publishEvent(new HistoryCleared("chat"));
    }

    /** 摘要调用本身不能超预算；无响应模型在绝对超时后取消。 */
    @Test
    void memoryModelHasIndependentInputBudgetAndTimeout() {
        var properties = ContextMemoryFixtures.properties();
        properties.setMemoryModelTimeoutSeconds(1);
        var model = mock(ChatModel.class);
        var client = new MemoryModelClient(model, properties, new ContextTokenBudget(properties));
        assertThatThrownBy(() -> client.generate("压缩", "长数据".repeat(1000), 256, 100))
                .isInstanceOf(ContextLimitException.class);
        verifyNoInteractions(model);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.never());
        assertThatThrownBy(() -> client.generate("压缩", "{}", 256, 2000))
                .isInstanceOf(ContextLimitException.class).hasMessageContaining("超时");
    }
}
