/** 历史轮次划分：用户消息开启轮次，工具调用组必须完整配对，待确认和本轮新增记录保留原文。 */
package com.fancy.taxiagent.agentbase.memory;

import org.springframework.ai.chat.messages.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class HistoryTurns {
    private HistoryTurns() {}

    /** 返回可安全压缩的完整前缀，至少保留最近 keepTurns 个用户轮次。 */
    public static List<List<Message>> compressiblePrefix(List<Message> messages, int keepTurns) {
        List<List<Message>> turns = new ArrayList<>();
        List<Message> current = new ArrayList<>();
        for (Message message : messages) {
            if (message instanceof SystemMessage) {
                continue;
            }
            if (message instanceof UserMessage && !current.isEmpty()) {
                turns.add(List.copyOf(current));
                current.clear();
            }
            current.add(message);
        }
        if (!current.isEmpty()) {
            turns.add(List.copyOf(current));
        }
        List<List<Message>> prefix = new ArrayList<>();
        for (int i = 0; i < turns.size() - keepTurns; i++) {
            List<Message> turn = turns.get(i);
            if (turn.stream().anyMatch(message -> HistorySource.id(message) <= 0)
                    || !(turn.getLast() instanceof AssistantMessage assistant)
                    || !assistant.getToolCalls().isEmpty() || !paired(turn)) {
                break;
            }
            prefix.add(turn);
        }
        return prefix;
    }

    /** 模型请求不能带孤立的响应或缺失结果的调用组；等待确认时 Agent 不发起请求。 */
    public static void requirePaired(List<Message> messages) {
        if (!paired(messages)) {
            throw new ContextLimitException("会话包含未完成或不匹配的工具调用，无法安全构建上下文，请继续待确认流程。");
        }
    }

    private static boolean paired(List<Message> messages) {
        Map<String, String> pending = new HashMap<>();
        for (Message message : messages) {
            if (message instanceof SystemMessage) {
                continue;
            }
            if (message instanceof ToolResponseMessage response) {
                for (var item : response.getResponses()) {
                    if (!item.name().equals(pending.remove(item.id()))) {
                        return false;
                    }
                }
                continue;
            }
            if (!pending.isEmpty()) {
                return false;
            }
            if (message instanceof AssistantMessage assistant) {
                for (var call : assistant.getToolCalls()) {
                    if (pending.putIfAbsent(call.id(), call.name()) != null) {
                        return false;
                    }
                }
            }
        }
        return pending.isEmpty();
    }
}
