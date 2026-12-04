/** 对话 API：提交可靠邮箱并观察持久化事件，提供按请求身份重连和停止入口。 */
package com.fancy.taxiagent.controller;

import com.fancy.taxiagent.agentbase.chatinfo.ChatManager;
import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.MessageParser;
import com.fancy.taxiagent.agents.AgentStreamSupport;
import com.fancy.taxiagent.service.base.ChatMailbox;
import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import com.fancy.taxiagent.agentbase.task.ChatTaskStore;
import com.fancy.taxiagent.agentbase.task.TaskRules;
import com.fancy.taxiagent.annotation.RequirePermission;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.dto.ChatParamDTO;
import com.fancy.taxiagent.domain.response.Result;
import com.fancy.taxiagent.domain.vo.RestoreChatVO;
import com.fancy.taxiagent.security.UserTokenContext;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.web.bind.annotation.*;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;


import java.util.List;

@RestController
@RequestMapping("/chat/v2")
public class ChatController {
    @Resource
    private ChatMailbox mailbox;
    @Resource
    private ChatManager chatManager;
    @Resource
    private MessageMemory messageMemory;
    @Resource
    private MessageParser messageParser;
    @Resource
    private ChatTaskStore tasks;

    /** 发起普通对话；异步边界统一处理上下文与存储失败。 */
    @RequirePermission
    @PostMapping(value = "/c/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> chat(@PathVariable String id, @RequestBody ChatParamDTO chatParam) {
        String userId = UserTokenContext.getUserIdInString();
        return Flux.defer(() -> mailbox.submit(userId, id, chatParam, ChatMailboxStore.Kind.CHAT))
                .onErrorResume(failure -> Flux.just(AgentEvent.error(AgentStreamSupport.publicMessage(failure))));
    }

    /** 接收确认反馈并接续已保存的调用组。 */
    @RequirePermission
    @PostMapping(value = "/r/{id}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> resume(@PathVariable String id, @RequestBody ChatParamDTO chatParam) {
        String userId = UserTokenContext.getUserIdInString();
        return Flux.defer(() -> mailbox.submit(userId, id, chatParam, ChatMailboxStore.Kind.RESUME))
                .onErrorResume(failure -> Flux.just(AgentEvent.error(AgentStreamSupport.publicMessage(failure))));
    }

    /** 重连只读取已有请求的事件，after 使用最近收到的 cursor，不重新启动模型或工具。 */
    @RequirePermission
    @GetMapping(value = "/requests/{requestId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<AgentEvent> events(@PathVariable String requestId, @RequestParam(defaultValue = "0") long after) {
        String userId = UserTokenContext.getUserIdInString();
        return Flux.defer(() -> mailbox.observe(userId, requestId, after))
                .onErrorResume(failure -> Flux.just(AgentEvent.error(AgentStreamSupport.publicMessage(failure))));
    }

    /** 显式停止与 HTTP 断连分开，取消不会承诺撤销已经发出的业务操作。 */
    @RequirePermission
    @PostMapping("/requests/{requestId}/cancel")
    public Result cancel(@PathVariable String requestId) {
        try {
            mailbox.cancel(UserTokenContext.getUserIdInString(), requestId);
            return Result.ok();
        } catch (RuntimeException failure) {
            return Result.fail(400, AgentStreamSupport.publicMessage(failure));
        }
    }

    @RequirePermission
    @GetMapping("/restore")
    public Result getRestorableChat() {
        return Result.ok(chatManager.getRestorableChat(UserTokenContext.getUserIdInString()));
    }

    /** 查询当前用户的任务与待确认版本，重启后恢复不依赖前端保留最后意图。 */
    @RequirePermission
    @GetMapping("/tasks/{chatId}")
    public Result tasks(@PathVariable String chatId) {
        try {
            String userId = UserTokenContext.getUserIdInString();
            TaskRules.identity(userId, chatId, null);
            String canonical = mailbox.canonicalChat(userId, chatId);
            messageMemory.requireOwner(userId, canonical);
            return Result.ok(tasks.list(userId, canonical, 32).stream().map(com.fancy.taxiagent.agentbase.task.ChatTask::view).toList());
        } catch (RuntimeException failure) {
            return Result.fail(400, AgentStreamSupport.publicMessage(failure));
        }
    }

    @RequirePermission
    @PostMapping("/restore")
    public Result restore() {
        String userId = UserTokenContext.getUserIdInString();
        RestoreChatVO vo = chatManager.restoreChat(userId);
        if (vo == null) {
            return Result.fail(404, "没有可恢复的对话");
        }
        List<Message> messages = messageMemory.get(userId, vo.getChatId(), 100);
        vo.setMessages(messageParser.simpleParse(messages));
        vo.setTasks(tasks.list(userId, vo.getChatId(), 32).stream().map(com.fancy.taxiagent.agentbase.task.ChatTask::view).toList());
        return Result.ok(vo);
    }

    @RequirePermission
    @PostMapping("/lock/{id}")
    public Result lockChat(@PathVariable String id) {
        messageMemory.requireOwner(UserTokenContext.getUserIdInString(), id);
        chatManager.lockChat(id);
        return Result.ok();
    }

    @RequirePermission
    @PostMapping("/newuuid")
    public Result newUUID() {
        return Result.ok(chatManager.getUUID());
    }
}
