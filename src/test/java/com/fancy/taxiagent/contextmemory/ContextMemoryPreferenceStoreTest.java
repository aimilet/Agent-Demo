/** 偏好存储与注入测试：核对跨会话复用、用户隔离、当前要求优先、删除过滤和过期任务拒绝。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.config.ChatMemoryProperties;
import com.fancy.taxiagent.domain.entity.*;
import com.fancy.taxiagent.mapper.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryPreferenceStoreTest {
    private final UserPreferenceMapper mapper = mock(UserPreferenceMapper.class);
    private final ChatMemoryCursorMapper cursors = mock(ChatMemoryCursorMapper.class);
    private final PreferenceStore store = new PreferenceStore(mapper, cursors, new ChatMemoryProperties());

    private UserPreference preference(boolean deleted) {
        return UserPreference.builder().userId("1").preferenceKey("vehicle_type").preferenceValue("1")
                .sourceChatId("old_chat").sourceMessageId(10L).sourceQuote("以后默认快车").deleted(deleted).build();
    }

    /** 不同会话读同一用户的偏好，本次显式选择仍作为原始用户消息保留在末尾。 */
    @Test
    void stablePreferenceCrossesChatsAndCurrentChoiceStaysAuthoritative() {
        when(mapper.selectList(any())).thenReturn(List.of(preference(false)));
        var memory = mock(MessageMemory.class);
        var context = ContextMemoryFixtures.builder(memory, ContextMemoryFixtures.properties(), store);
        var current = new UserMessage("这次选专车");
        var first = context.build("指令", ContextMemoryFixtures.task("new_chat_a"), null, List.of(current), List.of());
        var second = context.build("指令", ContextMemoryFixtures.task("new_chat_b"), null, List.of(current), List.of());
        assertThat(first.getLast()).isEqualTo(current);
        assertThat(second.getLast()).isEqualTo(current);
        assertThat(first.stream().map(Message::getText).toList()).anyMatch(text ->
                text.contains("vehicle_type") && text.contains("本次用户要求优先") && text.contains("不表示下单授权"));
        assertThat(store.context("2")).isEmpty();
        verify(memory, never()).save(anyString(), anyString(), anyList());
    }

    /** 删除值不再注入，旧游标任务也不能调用任何偏好写入。 */
    @Test
    void tombstonesAreExcludedAndStaleJobsCannotWrite() {
        when(mapper.selectList(any())).thenReturn(List.of(preference(true)));
        assertThat(store.context("1")).isEmpty();
        clearInvocations(mapper);
        var expected = ChatMemoryCursor.builder().chatId("old_chat").userId("1")
                .processedMessageId(0L).revision(0L).pendingMessageId(10L).build();
        when(cursors.advance(anyString(), anyString(), anyLong(), anyLong(), anyLong())).thenReturn(0);
        assertThat(store.commit(expected, 10, List.of(preference(false)))).isFalse();
        verifyNoInteractions(mapper);
        store.historyCleared(new HistoryCleared("old_chat"));
        verify(cursors).invalidate("old_chat");
    }

    /** 来源超出本批或属于其他用户时，进度和偏好都不得写入。 */
    @Test
    void invalidSourceCannotAdvanceExtractionProgress() {
        var expected = ChatMemoryCursor.builder().chatId("old_chat").userId("2")
                .processedMessageId(0L).revision(0L).build();
        assertThatThrownBy(() -> store.commit(expected, 10, List.of(preference(false))))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(cursors, mapper);
    }
}
