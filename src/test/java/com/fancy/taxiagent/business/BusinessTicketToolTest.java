/** 工单工具幂等身份：取真实运行请求与任务，不使用模型调用 ID 或前端用户字段作为授权。 */
package com.fancy.taxiagent.business;

import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.tool.TicketTool;
import com.fancy.taxiagent.constant.ToolContextKeyConstants;
import com.fancy.taxiagent.domain.dto.TicketCreateReqDTO;
import com.fancy.taxiagent.service.TicketService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BusinessTicketToolTest {
    /** 同一请求重复工具调用复用键，新一轮用户消息产生新键。 */
    @Test void repeatedToolCallsShareServerKeyAndNewRequestGetsAnotherKey() {
        TicketService service = mock(TicketService.class); AgentRun run = mock(AgentRun.class);
        TicketTool tool = new TicketTool(service, new ObjectMapper()); List<String> keys = new ArrayList<>();
        when(service.submitTicket(any())).thenAnswer(call -> { TicketCreateReqDTO dto = call.getArgument(0); keys.add(dto.getCreationKey()); return "T1"; });
        when(run.task()).thenReturn(new TaskContext("1", "chat", "request", "task", ChatIntent.SUPPORT, TaskAction.QUERY, null, null, 0, false));
        ToolContext context = new ToolContext(Map.of(ToolContextKeyConstants.USER_ID, "1", ToolContextKeyConstants.AGENT_RUN, run));
        tool.createTicket(null, "费用问题", "请核对账单", 1, 1, context);
        tool.createTicket(null, "费用问题", "请核对账单", 1, 1, context);
        when(run.task()).thenReturn(new TaskContext("1", "chat", "request2", "task", ChatIntent.SUPPORT, TaskAction.QUERY, null, null, 0, false));
        tool.createTicket(null, "费用问题", "请核对账单", 1, 1, context);
        assertThat(keys.get(0)).isEqualTo(keys.get(1)).matches("agent_[a-f0-9]{64}");
        assertThat(keys.get(2)).isNotEqualTo(keys.get(0));
    }
}
