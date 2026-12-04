/** 对话路由边界：由邮箱提供受执行权保护的 AgentRun，启动调用返回不代表处理完成。 */
package com.fancy.taxiagent.service;

import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.execution.ChatMailboxStore;
import com.fancy.taxiagent.domain.dto.ChatParamDTO;

public interface ChatService {
    /** 校验归属后按邮箱入口路由，确认反馈优先交给 Order 恢复。 */
    void chat(String id, ChatParamDTO parameter, AgentRun run, String userId, ChatMailboxStore.Kind route);
    /** 接续邮箱校验通过的订单确认反馈，不自行管理 HTTP 流。 */
    void resume(String id, ChatParamDTO parameter, AgentRun run, String userId);
}
