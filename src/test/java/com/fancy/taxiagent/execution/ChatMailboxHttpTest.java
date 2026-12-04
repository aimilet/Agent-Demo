/** HTTP 协议测试：使用真实 MVC 参数绑定和 SSE 输出，仅替换邮箱，检查事件格式与非字符串输入拒绝。 */
package com.fancy.taxiagent.execution;

import com.fancy.taxiagent.controller.ChatController;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.dto.ChatParamDTO;
import com.fancy.taxiagent.security.UserToken;
import com.fancy.taxiagent.security.UserTokenContext;
import com.fancy.taxiagent.service.base.ChatMailbox;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;

import java.util.Map;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ChatMailboxHttpTest {
    /** 接口返回 SSE 而不是等待整轮完成的 JSON 数组，业务事件保持 type/payload 格式。 */
    @Test
    void chatReturnsSseWithRequestMetadataAndExistingBusinessPayload() throws Exception {
        ChatMailbox mailbox = mock(ChatMailbox.class);
        MockMvc http = http(mailbox);
        when(mailbox.submit(eq("1"), eq("chat"), any(), any())).thenReturn(Flux.just(
                new AgentEvent("request", Map.of("requestId", "r1", "status", "QUEUED")), AgentEvent.message("已保存")));
        UserTokenContext.set(UserToken.builder().userId(1L).role("USER").build());
        try {
            var started = http.perform(post("/chat/v2/c/chat").accept(MediaType.TEXT_EVENT_STREAM)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"prompt\":\"你好\",\"requestId\":\"r1\"}"))
                    .andExpect(request().asyncStarted()).andReturn();
            started.getAsyncResult(5000);
            var result = http.perform(asyncDispatch(started)).andExpect(status().isOk())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)).andReturn();
            assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("data:", "\"type\":\"message\"", "\"payload\":\"已保存\"");
            var input = org.mockito.ArgumentCaptor.forClass(ChatParamDTO.class);
            verify(mailbox).submit(eq("1"), eq("chat"), input.capture(), any());
            assertThat(input.getValue().getRequestId()).isEqualTo("r1");
        } finally { UserTokenContext.clear(); }
    }

    /** JSON 数字不会被 MVC/Jackson 隐式转成 prompt，绑定失败时不提交任何任务。 */
    @Test
    void httpRejectsNonStringPromptBeforeMailboxSubmission() throws Exception {
        ChatMailbox mailbox = mock(ChatMailbox.class);
        http(mailbox).perform(post("/chat/v2/c/chat").accept(MediaType.TEXT_EVENT_STREAM)
                .contentType(MediaType.APPLICATION_JSON).content("{\"prompt\":123}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(mailbox);
    }

    /** 独立 MVC 环境不连接外部数据库，也不改变既有鉴权组件。 */
    private MockMvc http(ChatMailbox mailbox) {
        ChatController controller = new ChatController();
        ReflectionTestUtils.setField(controller, "mailbox", mailbox);
        return MockMvcBuilders.standaloneSetup(controller).build();
    }
}
