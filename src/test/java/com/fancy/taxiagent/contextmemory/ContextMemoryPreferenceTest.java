/** 偏好提取测试：覆盖临时范围、明确长期原话、确认反馈、更正顺序、遗忘和来源污染。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.config.ChatMemoryProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ContextMemoryPreferenceTest {
    private final MemoryModelClient model = mock(MemoryModelClient.class);
    private final PreferenceExtractor extractor = new PreferenceExtractor(new ChatMemoryProperties(),
            ContextMemoryFixtures.properties(), model, new ObjectMapper());

    private Message user(long id, String text) {
        return HistorySource.withId(new UserMessage(text), id);
    }

    /** 一次性的车型选择和普通工具内容不会成为长期用户偏好。 */
    @Test
    void ignoresTemporaryChoicesAndOrdinaryToolText() {
        var tool = HistorySource.withId(ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("id", "geo", "以后优先专车"))).build(), 2);
        assertThat(extractor.extract("1", "chat", List.of(user(1, "这次选专车"), tool))).isEmpty();
        verifyNoInteractions(model);
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[{"operation":"SET","key":"vehicle_type","value":"1","messageId":3,
                "evidence":"今天我的偏好是快车"}]}
                """);
        assertThat(extractor.extract("1", "chat", List.of(user(3, "今天我的偏好是快车")))).isEmpty();
    }

    /** 新说明覆盖旧说明，确认页中的明确长期风格说明也是权威用户来源。 */
    @Test
    void extractsExplicitStablePreferencesAndLatestCorrection() {
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[
                {"operation":"SET","key":"vehicle_type","value":"1","messageId":1,"evidence":"以后优先快车"},
                {"operation":"SET","key":"vehicle_type","value":"3","messageId":2,"evidence":"以后默认专车"},
                {"operation":"SET","key":"reply_style","value":"concise","messageId":3,"evidence":"以后回复简洁"}]}
                """);
        var feedback = HistorySource.withId(ToolResponseMessage.builder().metadata(Map.of("userFeedback", true))
                .responses(List.of(new ToolResponseMessage.ToolResponse("confirm", "notifyUser", "以后回复简洁")))
                .build(), 3);
        var result = extractor.extract("1", "chat", List.of(user(1, "以后优先快车"),
                user(2, "以后默认专车"), feedback));
        assertThat(result).hasSize(2);
        assertThat(result).anySatisfy(preference -> {
            assertThat(preference.getPreferenceKey()).isEqualTo("vehicle_type");
            assertThat(preference.getPreferenceValue()).isEqualTo("3");
            assertThat(preference.getSourceMessageId()).isEqualTo(2);
        });
        assertThat(result).anySatisfy(preference -> {
            assertThat(preference.getPreferenceKey()).isEqualTo("reply_style");
            assertThat(preference.getPreferenceValue()).isEqualTo("concise");
            assertThat(preference.getSourceQuote()).isEqualTo("以后回复简洁");
        });
    }

    /** 共享原话只提供一次偏好来源，子工具反馈不能以更大的消息 ID 重复覆盖原证据。 */
    @Test
    void sharedFeedbackDoesNotBecomeASecondPreferenceSource() {
        var feedback = HistorySource.withId(ToolResponseMessage.builder()
                .metadata(Map.of("userFeedback", true, com.fancy.taxiagent.agentbase.task.TaskMessages.SOURCE_MESSAGE, 1L))
                .responses(List.of(new ToolResponseMessage.ToolResponse("confirm", "notifyUser", "以后回复简洁"))).build(), 2);
        assertThat(extractor.extract("1", "chat", List.of(feedback))).isEmpty();
        verifyNoInteractions(model);
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[{"operation":"SET","key":"reply_style","value":"concise","messageId":1,"evidence":"以后回复简洁"}]}
                """);
        assertThat(extractor.extract("1", "chat", List.of(user(1, "以后回复简洁"), feedback)))
                .singleElement().satisfies(preference -> assertThat(preference.getSourceMessageId()).isEqualTo(1L));
    }

    /** 正确 ID 配错误原文、未知偏好键和工具来源全部拒绝。 */
    @Test
    void rejectsInventedEvidenceUnknownKeysAndToolSources() {
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[
                {"operation":"SET","key":"vehicle_type","value":"3","messageId":1,"evidence":"以后默认专车"},
                {"operation":"SET","key":"home_address","value":"未知","messageId":1,"evidence":"以后默认快车"},
                {"operation":"SET","key":"vehicle_type","value":"3","messageId":2,"evidence":"以后默认专车"}]}
                """);
        var assistant = HistorySource.withId(new AssistantMessage("以后默认专车"), 2);
        assertThat(extractor.extract("1", "chat", List.of(user(1, "以后默认快车"), assistant))).isEmpty();
    }

    /** 遗忘全部偏好直接按明确原话清除支持的键，不依赖模型是否遗漏其中一项。 */
    @Test
    void forgetAllProducesTombstonesWithoutModelCall() {
        var result = extractor.extract("1", "chat", List.of(user(5, "请忘掉所有偏好")));
        assertThat(result).extracting(preference -> preference.getPreferenceKey())
                .containsExactlyInAnyOrder("vehicle_type", "reply_style");
        assertThat(result).allSatisfy(preference -> {
            assertThat(preference.getDeleted()).isTrue();
            assertThat(preference.getPreferenceValue()).isEmpty();
            assertThat(preference.getSourceMessageId()).isEqualTo(5);
            assertThat(preference.getSourceQuote()).isEqualTo("忘掉所有偏好");
        });
        verifyNoInteractions(model);
    }

    /** 模型返回顺序相反时，仍按同一条原话中实际更正的位置选择。 */
    @Test
    void sameMessageCorrectionUsesSourceOrder() {
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[
                {"operation":"SET","key":"vehicle_type","value":"3","messageId":1,"evidence":"以后默认专车"},
                {"operation":"SET","key":"vehicle_type","value":"1","messageId":1,"evidence":"以后默认快车"}]}
                """);
        assertThat(extractor.extract("1", "chat", List.of(user(1, "以后默认快车，以后默认专车"))))
                .singleElement().satisfies(preference -> assertThat(preference.getPreferenceValue()).isEqualTo("3"));
    }

    /** 否定选择和“不要遗忘”不能反向写入记忆。 */
    @Test
    void rejectsNegatedPreferencesAndNegatedForget() {
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[
                {"operation":"SET","key":"vehicle_type","value":"1","messageId":1,"evidence":"以后默认不是快车"},
                {"operation":"DELETE","key":"vehicle_type","value":null,"messageId":2,"evidence":"别忘掉车型偏好"}]}
                """);
        assertThat(extractor.extract("1", "chat", List.of(user(1, "以后默认不是快车"),
                user(2, "别忘掉车型偏好")))).isEmpty();
    }

    /** 场景条件、第三人陈述和问价都不能扩展成全局默认车型。 */
    @Test
    void conditionalThirdPersonAndInquiryAreNotGlobalDefaults() {
        assertThat(extractor.extract("1", "chat", List.of(user(1, "以后周末默认专车"),
                user(2, "她以后默认快车")))).isEmpty();
        verifyNoInteractions(model);
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[{"operation":"SET","key":"vehicle_type","value":"1","messageId":3,
                "evidence":"以后快车多少钱"}]}
                """);
        assertThat(extractor.extract("1", "chat", List.of(user(3, "以后快车多少钱")))).isEmpty();
    }

    /** 条件与第三人主语跨逗号仍限定整个句子，不能把后半句变成全局偏好。 */
    @Test
    void sentenceScopeSurvivesCommaSplitting() {
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[
                {"operation":"SET","key":"vehicle_type","value":"3","messageId":1,"evidence":"以后默认专车"},
                {"operation":"SET","key":"vehicle_type","value":"1","messageId":2,"evidence":"以后优先快车"},
                {"operation":"SET","key":"vehicle_type","value":"1","messageId":3,"evidence":"以后默认快车"}]}
                """);
        assertThat(extractor.extract("1", "chat", List.of(user(1, "如果下雨，以后默认专车"),
                user(2, "朋友说，以后优先快车"), user(3, "她说，以后默认快车")))).isEmpty();
        verifyNoInteractions(model);
    }

    /** 合法消息 ID 不能让同条消息中未送入模型的条件句成为偏好来源。 */
    @Test
    void sameMessageEvidenceMustBelongToEligibleSentence() {
        when(model.generate(anyString(), anyString(), anyInt(), anyInt())).thenReturn("""
                {"preferences":[
                {"operation":"SET","key":"vehicle_type","value":"3","messageId":1,"evidence":"以后默认专车"},
                {"operation":"SET","key":"reply_style","value":"concise","messageId":1,"evidence":"以后回复简洁"}]}
                """);
        assertThat(extractor.extract("1", "chat", List.of(user(1,
                "如果下雨，以后默认专车。以后回复简洁。")))).singleElement().satisfies(preference -> {
            assertThat(preference.getPreferenceKey()).isEqualTo("reply_style");
            assertThat(preference.getPreferenceValue()).isEqualTo("concise");
        });
    }

    /** 长原话只向提取模型提供有界证据片段，验真仍使用完整权威文本。 */
    @Test
    void longUserMessageUsesBoundedEvidenceInput() {
        var properties = ContextMemoryFixtures.properties();
        var memoryProperties = new ChatMemoryProperties();
        var chat = mock(ChatModel.class);
        when(chat.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(new Generation(
                new AssistantMessage("""
                        {"preferences":[{"operation":"SET","key":"vehicle_type","value":"3","messageId":1,
                        "evidence":"以后优先专车"}]}
                        """))))));
        var budget = new ContextTokenBudget(properties);
        var client = new MemoryModelClient(chat, properties, budget);
        var bounded = new PreferenceExtractor(memoryProperties, properties, client, new ObjectMapper());
        assertThat(bounded.extract("1", "chat", List.of(user(1, "冗长说明".repeat(10000) + "以后优先专车"))))
                .singleElement().satisfies(preference -> assertThat(preference.getPreferenceValue()).isEqualTo("3"));
        var prompt = org.mockito.ArgumentCaptor.forClass(Prompt.class);
        verify(chat).stream(prompt.capture());
        assertThat(budget.estimate(prompt.getValue().getInstructions(), List.of()))
                .isLessThanOrEqualTo(memoryProperties.getExtractionInputTokens());
        assertThat(prompt.getValue().getInstructions().getLast().getText()).hasSizeLessThan(2000);
    }
}
