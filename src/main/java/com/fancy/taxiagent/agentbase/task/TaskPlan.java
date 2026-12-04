/** 有界任务计划：同意图合并，依赖按拓扑顺序声明；只有独立只读专家可并行。 */
package com.fancy.taxiagent.agentbase.task;

import com.fancy.taxiagent.agentbase.execution.MailboxException;
import java.util.*;

public record TaskPlan(List<Step> steps) {
    public record Step(ChatIntent intent, TaskAction action, String taskId, String question, List<Integer> dependsOn) {
        public Step { dependsOn = List.copyOf(dependsOn); }
        public boolean readOnly() { return TaskToolPolicy.readOnly(intent, action); }
        /** 闲聊和拒绝答复没有业务写入；其他非只读步骤仍受单写与依赖约束。 */
        public boolean businessWrite() { return !readOnly() && intent != ChatIntent.OTHER && intent != ChatIntent.DANGER; }
    }
    public TaskPlan { steps = List.copyOf(steps); }

    /** 代码验证图边界与授权，模型只能描述任务，不能选择无限委派或改写用户确认。 */
    public void validate(int maximum, String original) {
        if (steps.isEmpty() || steps.size() > maximum || maximum > 4) throw new MailboxException("本次任务数量超出委派上限。");
        Set<ChatIntent> intents = new HashSet<>();
        int writeIndex = -1;
        for (int index = 0; index < steps.size(); index++) {
            Step step = steps.get(index);
            if (step.intent() == null || step.intent() == ChatIntent.COORDINATOR || step.action() == null
                    || !intents.add(step.intent()) || step.question() == null || step.question().isBlank()
                    || steps.size() > 1 && step.question().length() > 2048)
                throw new MailboxException("任务计划的意图、子问题或重复委派不合法。");
            if (step.intent() == ChatIntent.DANGER && steps.size() != 1) throw new MailboxException("危险意图不能和业务任务一起执行。");
            Set<Integer> dependencies = new HashSet<>(step.dependsOn());
            final int position = index;
            if (dependencies.size() != step.dependsOn().size() || dependencies.stream().anyMatch(value -> value == null || value < 0)
                    || dependencies.stream().anyMatch(value -> value >= position)) throw new MailboxException("任务依赖必须引用前面的独立步骤。");
            if (step.businessWrite()) {
                if (writeIndex >= 0) throw new MailboxException("本次复合请求只能包含一个业务写任务，请分别提交。");
                writeIndex = index;
            }
            if (step.readOnly() && step.action() != TaskAction.QUERY) throw new MailboxException("查询专家不能执行订单写动作。");
            if (step.action() == TaskAction.CONFIRM && !TaskRules.approval(original)) throw new MailboxException("请用独立明确的确认原话提交当前报价。");
            if (step.action() == TaskAction.CANCEL && !TaskRules.cancellation(original)) throw new MailboxException("请明确说明取消当前草稿。");
        }
        if (writeIndex >= 0 && steps.size() > 1) {
            // 所有写前步骤必须完成，写后的只读步骤必须等待业务事实，禁止声明无依赖绕开顺序。
            for (int index = 0; index < writeIndex; index++) {
                if (!steps.get(writeIndex).dependsOn().contains(index)) throw new MailboxException("业务写任务必须等待前面的查询结果。");
            }
            for (int index = writeIndex + 1; index < steps.size(); index++) {
                if (!steps.get(index).dependsOn().contains(writeIndex)) throw new MailboxException("写操作之后的查询必须引用其执行结果。");
            }
        }
    }

    public static TaskPlan single(TaskDecision decision, String original) {
        return new TaskPlan(List.of(new Step(decision.intent(), decision.action(), decision.taskId(), original, List.of())));
    }
}
