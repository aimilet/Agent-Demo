/** 任务只读工具：查询草稿及已创建订单的真实引用，供规则和订单查询专家使用。 */
package com.fancy.taxiagent.agentbase.tool;

import com.fancy.taxiagent.agentbase.task.ChatTaskStore;
import com.fancy.taxiagent.agentbase.task.TaskToolContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class TaskInfoTool {
    private final ChatTaskStore tasks;
    private final ObjectMapper json;

    /** 未生成订单 ID 时明确返回草稿事实，不能从历史模型回复伪造真实订单。 */
    @Tool(description = "读取本轮明确引用的订单任务事实。草稿尚未创建时不会提供订单号；已创建订单的实时进度仍需调用订单查询工具。")
    public String getTaskFacts(ToolContext context) {
        var task = TaskToolContext.task(context);
        var facts = tasks.sharedFacts(task);
        if (facts.isEmpty()) return "本轮没有明确引用的订单任务，请说明目标订单。";
        try { return json.writeValueAsString(facts); }
        catch (JsonProcessingException invalid) { throw new IllegalStateException("任务事实序列化失败", invalid); }
    }
}
