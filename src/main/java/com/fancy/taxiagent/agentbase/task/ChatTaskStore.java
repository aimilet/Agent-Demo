/** 任务存储边界：权威状态、确认、历史关联与共享事实；写入由会话执行者的短事务保护。 */
package com.fancy.taxiagent.agentbase.task;

import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import org.springframework.ai.chat.messages.Message;
import java.util.List;
import java.util.Map;

public interface ChatTaskStore {
    /** 只验证用户、任务归属和明确提供的确认，普通询问不受另一任务的确认门槛影响。 */
    void validateSubmission(String userId, String chatId, String taskId, String confirmationId, boolean resume);
    /** 在执行者事务内选择或建立任务；第一版同一聊天只保留一条未完成下单任务。 */
    TaskContext bind(String userId, String chatId, String requestId, ChatIntent intent, TaskAction action,
            String taskHint, String selectedTaskId, String confirmationId);
    /** 读取有界任务索引，服务于路由和界面恢复。 */
    List<ChatTask> list(String userId, String chatId, int limit);
    /** 校验身份后读取权威任务，旧历史版本不能恢复已清空的上下文。 */
    ChatTask get(String userId, String chatId, String taskId);
    /** 只检查绑定与历史版本；临界段原执行者仍可保存真实结束事实。 */
    void requireBinding(String userId, String chatId, String taskId, long historyRevision);
    /** 按任务关联分页读取原始消息，不能混入同意图的其他订单。 */
    List<Message> page(TaskContext context, long after, int limit);
    /** 消息关联与权威聊天记录在同一事务内提交。 */
    void link(TaskContext context, List<Message> saved);
    /** 以状态版本提交工具结果，参数或报价变更使旧确认和授权失效。 */
    ChatTask commitOrder(TaskContext context, ChatTask expected, Map<String, String> fields, String createdOrderId);
    /** 保存当前报价的真实待确认调用，确认 ID 与产生它的请求绑定。 */
    void publishConfirmation(TaskContext context, String confirmationId, String callId);
    /** 反馈、确认消费和历史配对一起提交；只有明确同意且绑定最新报价才获得创建授权。 */
    void acceptFeedback(TaskContext context, String feedback);
    /** 明确取消尚未创建的下单草稿，不代替已创建订单的业务取消。 */
    void cancelDraft(TaskContext context);
    /** 请求结束与逻辑任务状态独立，查询结束不能清除订单确认。 */
    void requestFinished(String userId, String chatId, String taskId, ChatMailboxStore.Status status, boolean quarantine);
    /** 原临界段确实结束并保存事实后清除任务隔离。 */
    void settled(String userId, String chatId, String taskId);
    /** 最少必要的跨任务事实，仅由当前用户拥有的订单任务提供。 */
    Map<String, Object> sharedFacts(TaskContext context);
    /** 查找用户最新的未完成订单会话，恢复不依赖最近一次分类缓存。 */
    String restorableChat(String userId);
}
