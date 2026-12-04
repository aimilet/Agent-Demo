/** 领域 Agent 演示入口：保留固定演示用户，通过与普通接口相同的可靠邮箱运行。 */
package com.fancy.taxiagent.controller;

import com.fancy.taxiagent.service.base.ChatMailbox;
import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.dto.ChatParamDTO;
import jakarta.annotation.Resource;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;

/**
 * 订单Agent测试控制器
 * 用于测试 OrderAgent，无需登录，硬编码 userId
 */
@RestController
@RequestMapping("/order")
public class Chat2Controller {

    private static final String TEST_USER_ID = "1877239021464317952";

    @Resource
    private ChatMailbox mailbox;

    /**
     * 正常对话接口
     * 
     * @param chatId    对话ID
     * @param chatParam 对话参数
     * @return 流式响应
     */
    @PostMapping(value = "/chat/{chatId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> chat(@PathVariable String chatId, @RequestBody ChatParamDTO chatParam) {
        return mailbox.submit(TEST_USER_ID, chatId, chatParam, ChatMailboxStore.Kind.ORDER);
    }

    /**
     * 用户确认后恢复对话接口
     * 
     * @param chatId   对话ID
     * @param feedback 用户反馈与最新确认身份
     * @return 流式响应
     */
    @PostMapping(value = "/resume/{chatId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> resume(@PathVariable String chatId, @RequestBody ChatParamDTO feedback) {
        return mailbox.submit(TEST_USER_ID, chatId, feedback, ChatMailboxStore.Kind.RESUME);
    }

    /**
     * 日常咨询Agent测试接口
     *
     * @param chatId    对话ID
     * @param chatParam 对话参数
     * @return 流式响应
     */
    @PostMapping(value = "/daily/chat/{chatId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> dailyChat(@PathVariable String chatId, @RequestBody ChatParamDTO chatParam) {
        return mailbox.submit(TEST_USER_ID, chatId, chatParam, ChatMailboxStore.Kind.DAILY);
    }
}
