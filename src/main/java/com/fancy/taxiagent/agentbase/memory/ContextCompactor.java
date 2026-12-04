/** 上下文压缩器：按完成轮次分批摘要，只提交整个批次的覆盖游标，原始 history 始终不变。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class ContextCompactor {
    private final ChatContextProperties properties;
    private final ContextTokenBudget budget;
    private final ContextSnapshotStore store;
    private final ContextSummaryGenerator generator;

    public ContextCompactor(ChatContextProperties properties, ContextTokenBudget budget,
            ContextSnapshotStore store, ContextSummaryGenerator generator) {
        this.properties = properties;
        this.budget = budget;
        this.store = store;
        this.generator = generator;
    }

    /** 触发阈值是软阈值；保护区无法压缩时仍由 ContextBuilder 严格检查硬上限。 */
    public ChatContextSnapshot compact(ChatContextSnapshot snapshot, List<Message> fixed,
            List<Message> history, List<ToolCallback> callbacks) {
        ConversationSummary summary = generator.read(snapshot.getSummaryJson());
        List<Message> remaining = after(history, snapshot.getCoveredMessageId());
        if (estimate(fixed, summary, remaining, callbacks) <= properties.getCompressionTriggerTokens()) {
            return snapshot;
        }
        List<List<Message>> turns = HistoryTurns.compressiblePrefix(remaining, properties.getRecentTurns());
        int position = 0;
        while (position < turns.size()
                && estimate(fixed, summary, remaining, callbacks) > properties.getCompressionTargetTokens()) {
            List<Message> batch = new ArrayList<>();
            do {
                List<Message> candidate = new ArrayList<>(batch);
                candidate.addAll(turns.get(position));
                if (generator.inputTokens(summary, candidate) > properties.getSummaryBatchTokens()) {
                    if (batch.isEmpty()) {
                        throw new ContextLimitException("单个完整历史轮次超过摘要单批预算，请提高单批预算。");
                    }
                    break;
                }
                batch = candidate;
                position++;
                long possibleCursor = HistorySource.id(batch.getLast());
                if (estimate(fixed, summary, after(history, possibleCursor), callbacks)
                        + properties.getSummaryMaxTokens() <= properties.getCompressionTargetTokens()) {
                    break;
                }
            } while (position < turns.size());
            ConversationSummary next = generator.generate(summary, batch);
            long cursor = HistorySource.id(batch.getLast());
            snapshot = store.advance(snapshot, cursor, next);
            summary = next;
            remaining = after(history, cursor);
        }
        return snapshot;
    }

    public ConversationSummary read(ChatContextSnapshot snapshot) {
        return generator.read(snapshot.getSummaryJson());
    }

    public static List<Message> after(List<Message> history, long cursor) {
        return history.stream().filter(message -> HistorySource.id(message) == 0 || HistorySource.id(message) > cursor)
                .toList();
    }

    private int estimate(List<Message> fixed, ConversationSummary summary,
            List<Message> history, List<ToolCallback> callbacks) {
        List<Message> view = new ArrayList<>(fixed);
        if (!summary.equals(ConversationSummary.empty())) {
            view.add(new SystemMessage(summary.contextText()));
        }
        view.addAll(history);
        return budget.estimate(view, callbacks);
    }
}
