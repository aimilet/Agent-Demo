/** 复合请求协调器：绑定有界依赖计划，独立只读专家并行，业务写等待依赖，统一回复并等待真实子活动退出。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.config.ChatMailboxProperties;
import com.fancy.taxiagent.domain.dto.*;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

@Service
public class TaskCoordinator {
    private final ChatTaskStore tasks;
    private final MessageMemory memory;
    private final ObjectMapper json;
    private final ChatMailboxProperties properties;
    private final ExecutorService executor;

    public TaskCoordinator(ChatTaskStore tasks, MessageMemory memory, ObjectMapper json, ChatMailboxProperties properties,
            @Qualifier("chatChildExecutor") ExecutorService executor) {
        this.tasks = tasks; this.memory = memory; this.json = json; this.properties = properties; this.executor = executor;
    }
    public int maximum() { return properties.getMaxDelegations(); }

    /** 所有绑定在执行者短事务中完成，子任务直接执行，不重新入同一会话邮箱。 */
    public void invoke(TaskPlan plan, String chatId, String userId, ChatParamDTO input, AgentRun run,
            BiConsumer<AgentRun, String> invokeExpert) {
        if (!(run instanceof MailboxAgentRun parent)) throw new IllegalStateException("复合请求需要可靠邮箱执行上下文");
        plan.validate(maximum(), input.getPrompt());
        List<TaskContext> contexts = parent.guarded(() -> {
            TaskContext coordinator = tasks.bind(userId, chatId, input.getRequestId(), ChatIntent.COORDINATOR,
                    TaskAction.QUERY, null, null, null);
            parent.bindTask(coordinator);
            List<TaskContext> children = new ArrayList<>();
            for (int index = 0; index < plan.steps().size(); index++) {
                var step = plan.steps().get(index);
                String target = step.taskId();
                // 显式依赖前面的下单步骤时，后续查询引用服务端新建任务，而非编造尚未生成的任务 ID。
                if (target == null) for (Integer dependency : step.dependsOn()) {
                    if (children.get(dependency).order()) { target = children.get(dependency).taskId(); break; }
                }
                children.add(tasks.bind(userId, chatId, input.getRequestId(), step.intent(), step.action(),
                        step.intent() == ChatIntent.ORDER ? input.getTaskId() : null, target,
                        step.intent() == ChatIntent.ORDER ? input.getConfirmationId() : null));
            }
            try { parent.bindChildren(json.writeValueAsString(plan), children); }
            catch (JsonProcessingException invalid) { throw new IllegalStateException("执行计划序列化失败", invalid); }
            return List.copyOf(children);
        });
        Message source = parent.saveSharedInput(input.getPrompt(), contexts, plan.steps().stream().map(TaskPlan.Step::question).toList(), memory);
        parent.emit(new AgentEvent("plan", plan));
        parent.emit(new AgentEvent("task", tasks.get(userId, chatId, parent.task().taskId()).view()));
        List<TaskAgentRun> children = new ArrayList<>();
        for (int index = 0; index < contexts.size(); index++) {
            children.add(parent.child(index, contexts.get(index), new TaskAssignment(plan.steps().get(index).question(),
                    HistorySource.id(source), List.of())));
        }
        for (int index = 0; index < children.size(); index++) {
            TaskAgentRun child = children.get(index);
            TaskPlan.Step step = plan.steps().get(index);
            List<TaskAgentRun> dependencies = step.dependsOn().stream().map(children::get).toList();
            CompletableFuture.allOf(dependencies.stream().map(TaskAgentRun::completion).toArray(CompletableFuture[]::new))
                    .whenComplete((ignored, failure) -> {
                        if (parent.completion().isDone()) return;
                        if (failure != null) { child.skip("依赖任务失败，本业务步骤未执行。"); return; }
                        List<TaskResult> results = dependencies.stream().map(dependency -> dependency.completion().join()).toList();
                        if (results.stream().anyMatch(result -> !result.usable())) { child.skip("未取得完整依赖结果，本业务步骤未执行。"); return; }
                        if (step.businessWrite() && dependencies.stream().anyMatch(dependency ->
                                dependency.task().readOnly() && !dependency.hasQueryEvidence())) {
                            child.skip("前置查询仍需补充信息，尚无实际查询结果，本业务步骤未执行。");
                            return;
                        }
                        child.dependencies(results);
                        child.dispatch(() -> invokeExpert.accept(child, input.getPrompt()), executor);
                    });
        }
        // completion 记录子结果；settled 等待已经进入的回调/工具与排队启动真正退出。
        CompletableFuture.allOf(children.stream().map(TaskAgentRun::settled).toArray(CompletableFuture[]::new))
                .whenComplete((ignored, failure) -> {
                    if (parent.completion().isDone()) return;
                    try {
                        List<TaskResult> results = children.stream().map(child -> child.completion().join()).toList();
                        finish(parent, source, results);
                    } catch (RuntimeException error) { parent.fail(error); }
                });
    }

    /** 不额外付费调用汇总模型，使用权威任务结果按计划顺序组织完整回复。 */
    private void finish(MailboxAgentRun parent, Message source, List<TaskResult> results) {
        if (parent.yieldIfQueued()) return;
        String reply = String.join("\n\n", results.stream().map(result -> result.intent().displayName() + "：\n" + result.reply()).toList());
        List<Message> history = new ArrayList<>(List.of(source, new AssistantMessage(reply)));
        parent.checkpoint(history, 1, memory);
        parent.emit(AgentEvent.message(reply));
        Optional<TaskResult> waiting = results.stream().filter(result -> result.status() == ChatMailboxStore.Status.WAITING_CONFIRMATION).findFirst();
        boolean failed = results.stream().anyMatch(result -> !result.usable());
        ChatMailboxStore.Status status = failed ? ChatMailboxStore.Status.FAILED
                : waiting.isPresent() ? ChatMailboxStore.Status.WAITING_CONFIRMATION : ChatMailboxStore.Status.COMPLETED;
        String confirmation = waiting.map(result -> Objects.toString(result.task().get("confirmationId"), null)).orElse(null);
        parent.completeGroup(status, confirmation, failed ? "部分任务未完成，请根据各任务已保存结果继续。" : null);
    }

}
