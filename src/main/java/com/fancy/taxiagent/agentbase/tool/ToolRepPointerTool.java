/** 工具结果归档与回查：通过当前会话限定调用 ID，避免跨会话读取结果。 */
package com.fancy.taxiagent.agentbase.tool;

import com.fancy.taxiagent.constant.ToolContextKeyConstants;
import com.fancy.taxiagent.agentbase.memory.ToolResponseMemory;
import com.fancy.taxiagent.agentbase.task.TaskToolContext;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.agentbase.memory.ContextTokenBudget;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;


@Component
@Slf4j
@RequiredArgsConstructor
public class ToolRepPointerTool {

    private final ToolResponseMemory toolResponseMemory;
    private final ChatContextProperties properties;
    private final ContextTokenBudget budget;

    @Tool(description = "回查当前任务的真实工具结果。按字符分页，可用关键词定位；响应包含 nextOffset 和原文总长度。")
    public String getToolResponse(
            @ToolParam(description = "调用ID") String callId,
            @ToolParam(required = false, description = "起始字符偏移，默认0") Integer offset,
            @ToolParam(required = false, description = "最多返回的字符数，默认使用服务端页长") Integer limit,
            @ToolParam(required = false, description = "可选关键词，从 offset 开始定位") String keyword,
            ToolContext toolContext) {
        ToolNotifySupport.notifyToolListener(toolContext, "根据call_id查询调用过的工具结果 (getToolResponse)");
        if (callId == null || !callId.matches("[A-Za-z0-9_.:-]{1,128}")
                || (offset != null && offset < 0)
                || (limit != null && (limit < 1 || limit > properties.getToolRecallPageChars()))
                || (keyword != null && (keyword.isBlank() || keyword.length() > 128))) {
            throw new IllegalArgumentException("工具调用ID格式不正确");
        }
        if (toolContext == null || toolContext.getContext().get(ToolContextKeyConstants.CHAT_ID) == null) {
            throw new IllegalArgumentException("缺少当前任务会话上下文");
        }
        var task = TaskToolContext.task(toolContext);
        String response = toolResponseMemory.get(callId, task);
        if (response == null) {
            return "当前任务未找到该工具结果";
        }
        int total = response.codePointCount(0, response.length());
        int start = offset == null ? 0 : offset;
        if (start > total) {
            throw new IllegalArgumentException("回查偏移超过结果总长度");
        }
        if (keyword != null) {
            int found = response.indexOf(keyword, response.offsetByCodePoints(0, start));
            if (found < 0) {
                return "在指定偏移之后未找到关键词";
            }
            start = response.codePointCount(0, found);
        }
        int end = (int) Math.min((long) total, (long) start
                + (limit == null ? properties.getToolRecallPageChars() : limit));
        String header = pageHeader(callId, start, end, total);
        String content = response.substring(response.offsetByCodePoints(0, start), response.offsetByCodePoints(0, end));
        // 返回页本身也在工具预算内，nextOffset 指向真正返回的末尾，不跳过被截断内容。
        content = budget.prefix(content, properties.getToolResultMaxTokens() - budget.count(header) - 16);
        end = start + content.codePointCount(0, content.length());
        return pageHeader(callId, start, end, total) + content;
    }

    private String pageHeader(String callId, int start, int end, int total) {
        return "callId: " + callId + "\noffset: " + start + "\nnextOffset: " + end
                + "\ntotalChars: " + total + "\nhasMore: " + (end < total) + "\n";
    }

    /** 三个 Agent 共用手动分发参数校验，避免把字符串或小数静默转换为偏移。 */
    public String recall(JsonNode arguments, ToolContext context) {
        return getToolResponse(text(arguments, "callId"), integer(arguments, "offset"),
                integer(arguments, "limit"), text(arguments, "keyword"), context);
    }

    private Integer integer(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            throw new IllegalArgumentException("回查分页参数必须是整数");
        }
        return value.intValue();
    }

    private String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException("回查调用ID和关键词必须是字符串");
        }
        return value.textValue();
    }

    /**
     * 将真实工具结果持久化（用于 ToolResponse 指针）。
     */
    public void recordCalling(String callId, String response, ToolContext toolContext) {
        if (callId == null || callId.isBlank() || response == null) {
            return;
        }
        var task = TaskToolContext.task(toolContext);
        toolResponseMemory.save(callId, task, response);
    }

}



