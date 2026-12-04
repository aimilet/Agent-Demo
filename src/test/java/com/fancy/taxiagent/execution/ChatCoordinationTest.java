/** 第二阶段业务回归：真实协调器/专家/邮箱共同执行，模型与外部服务替身验证并行、授权和物理退出边界。 */
package com.fancy.taxiagent.execution;

import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.rag.RagService;
import com.fancy.taxiagent.agentbase.tool.RagTool;
import com.fancy.taxiagent.agentbase.tool.CurWeatherTool;
import com.fancy.taxiagent.agentbase.qweather.service.QWeatherLifeService;
import com.fancy.taxiagent.config.ChatMailboxProperties;
import com.fancy.taxiagent.domain.dto.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static com.fancy.taxiagent.execution.ChatTaskRoutingTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatCoordinationTest {
    /** 命中无关资料后选择无对应条款，不能只因执行过搜索就启动依赖的下单步骤。 */
    @Test
    void unrelatedRuleHitsCannotSatisfyAnOrderDependency() throws Exception {
        try (Harness h = new Harness()) {
            String text = "先查取消规则再准备下单";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.RULES, TaskAction.QUERY, "取消规则", List.of()),
                    step(ChatIntent.ORDER, TaskAction.NEW, "准备下单", List.of(0)))));
            when(h.rag.searchKnowledgeBase(anyString(), any())).thenReturn(ruleEvidence("通过我的工单联系人工客服。"));
            h.responses(ChatIntent.RULES, calls(call("rules", "searchKnowledgeBase", "{\"queryStr\":\"取消规则\"}")), ruleSelection());
            var events = h.send(text, "unrelated_rules", null, null, null);
            assertThat(status(h, "unrelated_rules")).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
            assertThat(events).filteredOn(event -> "message".equals(event.type())).extracting(event -> event.payload().toString())
                    .anyMatch(reply -> reply.contains("不能确认相关规则") && reply.contains("未执行"));
            verifyNoInteractions(h.rides);
        }
    }

    /** 只读专家当前及后续历史只含自己的子问题，完整原话仍一次保存并用于用户展示。 */
    @Test
    void travelAndCancellationQuestionsStayScopedAcrossTurns() throws Exception {
        try (Harness h = new Harness()) {
            String original = "我想去北京？顺便想问问打到车了能不能取消？";
            String travel = "我想去北京", rules = "打到车了能不能取消？";
            plan(h, original, new TaskPlan(List.of(step(ChatIntent.DAILY, TaskAction.QUERY, travel, List.of()),
                    step(ChatIntent.RULES, TaskAction.QUERY, rules, List.of()))));
            RagService search = mock(RagService.class);
            when(search.search(anyString())).thenReturn(List.of());
            RagTool actual = new RagTool(search, h.json);
            when(h.rag.searchKnowledgeBase(anyString(), any())).thenAnswer(call ->
                    actual.searchKnowledgeBase(call.getArgument(0), call.getArgument(1)));
            h.responses(ChatIntent.DAILY, new AssistantMessage("请提供出发地和北京的具体目的地。"));
            h.responses(ChatIntent.RULES, calls(call("cancel_rules", "searchKnowledgeBase", "{\"queryStr\":\"订单取消规则与费用\"}")),
                    ruleSelection());
            h.send(original, "scoped_rules", null, null, null);
            assertThat(status(h, "scoped_rules")).as("空检索沿用未完成规则查询的状态，不冒充已取得业务规则")
                    .isEqualTo(ChatMailboxStore.Status.FAILED);
            for (Prompt prompt : h.prompts) {
                assertThat(prompt.getInstructions()).filteredOn(UserMessage.class::isInstance).extracting(Message::getText)
                        .containsExactly(intent(prompt) == ChatIntent.DAILY ? travel : rules);
            }
            var raw = h.store.database.history("chat").stream().filter(UserMessage.class::isInstance).toList();
            assertThat(raw).extracting(Message::getText).containsExactly(original);
            long sourceId = HistorySource.id(raw.getFirst());
            var reloaded = h.taskHistory(h.task(ChatIntent.DAILY).taskId()).stream().filter(UserMessage.class::isInstance).toList();
            assertThat(reloaded).extracting(Message::getText).containsExactly(travel);
            assertThat(HistorySource.id(reloaded.getFirst())).isEqualTo(sourceId);
            assertThat(new MessageParser().simpleParse(h.store.database.history("chat")).getFirst().getContent()).isEqualTo(original);

            h.route("我从成都出发", ChatIntent.DAILY, TaskAction.QUERY, () -> null);
            h.responses(ChatIntent.DAILY, new AssistantMessage("请补充成都的具体出发地点。"));
            h.send("我从成都出发", "scoped_followup", null, null, null);
            assertThat(h.prompts.getLast().getInstructions()).filteredOn(UserMessage.class::isInstance).extracting(Message::getText)
                    .containsExactly(travel, "我从成都出发");
            verifyNoInteractions(h.rides);
        }
    }

    /** 用户原句缺少出发地时询价专家正常澄清，天气仍独立查询，整组不生成订单。 */
    @Test
    void estimateClarificationAndWeatherAreIndependentReadQueries() throws Exception {
        try (Harness h = new Harness()) {
            String text = "我想去北京，大概多少钱？北京的天气怎么样？";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.DAILY, TaskAction.QUERY, "去北京大概多少钱", List.of()),
                    step(ChatIntent.WEATHER, TaskAction.QUERY, "北京现在的天气怎么样", List.of()))));
            h.responses(ChatIntent.DAILY, new AssistantMessage("请提供出发地和北京的具体目的地，才能估价。"));
            h.responses(ChatIntent.WEATHER, weatherCall(), new AssistantMessage("北京当前天气晴"));
            List<AgentEvent> events = h.send(text, "estimate_weather", null, null, null);
            assertThat(status(h, "estimate_weather")).isEqualTo(ChatMailboxStore.Status.COMPLETED);
            assertThat(events).filteredOn(event -> event.type().equals("message")).extracting(event -> event.payload().toString())
                    .anyMatch(reply -> reply.contains("请提供出发地") && reply.contains("北京当前天气晴"));
            verifyNoInteractions(h.dailyTool, h.rides, h.userPOI);
            assertThat(h.store.tasks.list("1", "chat", 32)).noneMatch(task -> task.intent() == ChatIntent.ORDER);
            assertThat(h.store.database.history("chat")).filteredOn(UserMessage.class::isInstance).extracting(Message::getText).containsExactly(text);
        }
    }

    /** 起终点完整时只读估价和天气实际重叠执行，不能因日常意图串行化或隔离会话。 */
    @Test
    void actualEstimateAndWeatherExecuteInParallel() throws Exception {
        try (Harness h = new Harness()) {
            String text = "从南门去北京南站大概多少钱，北京天气怎么样";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.DAILY, TaskAction.QUERY, "南门到北京南站估价", List.of()),
                    step(ChatIntent.WEATHER, TaskAction.QUERY, "北京天气", List.of()))));
            h.responses(ChatIntent.DAILY, estimateCall(), new AssistantMessage("预估车费约 30 元"));
            h.responses(ChatIntent.WEATHER, weatherCall(), new AssistantMessage("北京当前天气晴"));
            CountDownLatch entered = new CountDownLatch(2), release = new CountDownLatch(1);
            when(h.dailyTool.estimatePrice(anyDouble(), anyDouble(), anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
                entered.countDown(); awaitIgnoringInterrupt(release); return "预估车费约 30 元";
            });
            when(h.weather.getWeatherByLatLon(anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
                entered.countDown(); awaitIgnoringInterrupt(release); return "当前天气晴";
            });
            h.mailbox.enqueue("1", "chat", new ChatParamDTO(text, "parallel_estimate", null, null, null), ChatMailboxStore.Kind.CHAT);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).as("估价与天气同时进入查询工具").isTrue();
                release.countDown();observe(h, "parallel_estimate");
                assertThat(status(h, "parallel_estimate")).isEqualTo(ChatMailboxStore.Status.COMPLETED);
                assertThat(h.store.blocked("chat")).isFalse();
                verifyNoInteractions(h.rides);
            } finally { release.countDown(); }
        }
    }

    /** 询价澄清没有真实证据，不能被当成满足前置条件；成功估价后才允许依赖订单开始。 */
    @Test
    void clarificationCannotStartDependentOrderButRealEstimateCan() throws Exception {
        for (boolean queried : List.of(false, true)) try (Harness h = new Harness()) {
            String text = "先询价再帮我准备下单";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.DAILY, TaskAction.QUERY, "查询车费", List.of()),
                    step(ChatIntent.ORDER, TaskAction.NEW, "准备下单", List.of(0)))));
            if (queried) {
                when(h.dailyTool.estimatePrice(anyDouble(), anyDouble(), anyDouble(), anyDouble(), any())).thenReturn("预估车费约 30 元");
                h.responses(ChatIntent.DAILY, estimateCall(), new AssistantMessage("预估车费约 30 元"));
                h.responses(ChatIntent.ORDER, quote(h.json, "dependent_quote", parameters("南门", "北京南站")));
            } else h.responses(ChatIntent.DAILY, new AssistantMessage("请先提供出发地"));
            List<AgentEvent> events = h.send(text, "estimate_dependency", null, null, null);
            if (queried) {
                assertThat(status(h, "estimate_dependency")).isEqualTo(ChatMailboxStore.Status.WAITING_CONFIRMATION);
                assertThat(events).anyMatch(event -> event.type().equals("confirm"));
            } else {
                assertThat(status(h, "estimate_dependency")).isEqualTo(ChatMailboxStore.Status.FAILED);
                assertThat(events).anySatisfy(event -> {
                    assertThat(event.payload()).isInstanceOf(TaskResult.class);
                    TaskResult result = (TaskResult) event.payload();
                    assertThat(result.intent()).isEqualTo(ChatIntent.ORDER);
                    assertThat(result.reply()).contains("前置查询仍需补充信息");
                });
                assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
            }
            verifyNoInteractions(h.rides);
        }
    }

    /** 路线接口未取得结果时，工具失败不能生成可用于下单依赖的价格事实。 */
    @Test
    void failedDailyEstimateDoesNotStartDependentOrder() throws Exception {
        try (Harness h = new Harness()) {
            String text = "估价后准备下单";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.DAILY, TaskAction.QUERY, "估价", List.of()),
                    step(ChatIntent.ORDER, TaskAction.NEW, "准备下单", List.of(0)))));
            when(h.dailyTool.estimatePrice(anyDouble(), anyDouble(), anyDouble(), anyDouble(), any())).thenReturn("暂时无法获取路径规划结果，无法估算价格。");
            h.responses(ChatIntent.DAILY, estimateCall(), new AssistantMessage("路线暂不可用"));
            h.send(text, "failed_estimate", null, null, null);
            assertThat(status(h, "failed_estimate")).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
            verifyNoInteractions(h.rides);
        }
    }

    /** 查看草稿与天气并行时重发原报价，任务事件和确认事件连续发布，原订单历史仍未消费。 */
    @Test
    void viewingDraftAndWeatherKeepsOriginalConfirmationAndTaskBinding() throws Exception {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "original", parameters("南门", "北京南站")));
            h.send("叫车", "original_quote", null, null, null);
            ChatTask order = h.order();List<Message> before = h.taskHistory(order.taskId());
            String text = "查看当前下单草稿，并查北京天气";
            plan(h, text, new TaskPlan(List.of(new TaskPlan.Step(ChatIntent.ORDER_QUERY, TaskAction.QUERY, order.taskId(), "查看当前下单草稿", List.of()),
                    step(ChatIntent.WEATHER, TaskAction.QUERY, "北京天气", List.of()))));
            h.responses(ChatIntent.WEATHER, weatherCall(), new AssistantMessage("北京当前天气晴"));
            List<AgentEvent> events = h.send(text, "parallel_view", null, null, null);
            int confirmation = java.util.stream.IntStream.range(0, events.size()).filter(i -> events.get(i).type().equals("confirm")).findFirst().orElseThrow();
            assertThat(events.get(confirmation - 1).type()).isEqualTo("task");
            assertThat(((Map<?, ?>) events.get(confirmation - 1).payload()).get("taskId")).isEqualTo(order.taskId());
            assertThat(h.order()).isEqualTo(order);
            assertThat(h.taskHistory(order.taskId())).containsExactlyElementsOf(before);
            assertThat(status(h, "parallel_view")).isEqualTo(ChatMailboxStore.Status.COMPLETED);
            verifyNoInteractions(h.rides);
        }
    }

    /** 两个只读工具实际重叠执行；依赖都成功后才报价，用户原话一次保存，确认前没有业务订单。 */
    @Test
    void parallelReadsFinishBeforeOrderAndRestoreOneCombinedReply() throws Exception {
        try (Harness h = new Harness()) {
            String text = "先查北京南站天气和宠物规则，再帮我叫车";
            plan(h, text, readThenOrder());
            reads(h);
            h.responses(ChatIntent.ORDER, quote(h.json, "combined", parameters("南门", "北京南站")));
            CountDownLatch entered = new CountDownLatch(2), weatherRelease = new CountDownLatch(1), rulesRelease = new CountDownLatch(1);
            when(h.weather.getWeatherByLatLon(anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
                entered.countDown(); awaitIgnoringInterrupt(weatherRelease); return "当前天气晴";
            });
            when(h.rag.searchKnowledgeBase(anyString(), any())).thenAnswer(invocation -> {
                entered.countDown(); awaitIgnoringInterrupt(rulesRelease); return ruleEvidence("允许按规则携带宠物");
            });
            h.mailbox.enqueue("1", "chat", new ChatParamDTO(text, "combined", null, null, null), ChatMailboxStore.Kind.CHAT);
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).as("天气与规则实际并行进入工具").isTrue();
                assertThat(status(h, "combined")).isEqualTo(ChatMailboxStore.Status.RUNNING);
                assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
                weatherRelease.countDown();
                waitUntil(() -> childCompleted(h, "combined", ChatIntent.WEATHER));
                assertThat(status(h, "combined")).isEqualTo(ChatMailboxStore.Status.RUNNING);
                assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
                rulesRelease.countDown();
                List<AgentEvent> events = observe(h, "combined");
                assertThat(status(h, "combined")).isEqualTo(ChatMailboxStore.Status.WAITING_CONFIRMATION);
                assertThat(events).filteredOn(event -> event.type().equals("plan")).hasSize(1);
                assertThat(events).filteredOn(event -> event.type().equals("confirm")).hasSize(1);
                String reply = events.stream().filter(event -> event.type().equals("message")).map(event -> event.payload().toString())
                        .reduce("", String::concat);
                assertThat(reply).contains("当前天气晴", "允许按规则携带宠物", "明确确认");
                Prompt order = h.prompts.stream().filter(prompt -> intent(prompt) == ChatIntent.ORDER).findFirst().orElseThrow();
                assertThat(order.getInstructions()).filteredOn(UserMessage.class::isInstance).extracting(Message::getText)
                        .containsExactly(text);
                assertThat(order.getInstructions()).filteredOn(SystemMessage.class::isInstance).extracting(Message::getText)
                        .anyMatch(value -> value.contains("dependencies") && value.contains("当前天气晴") && value.contains("允许按规则携带宠物"));
                List<Message> log = h.store.database.history("chat");
                assertThat(log).filteredOn(UserMessage.class::isInstance).extracting(Message::getText).containsExactly(text);
                List<SimpleMessage> restored = new MessageParser().simpleParse(log);
                assertThat(restored).hasSize(2);
                assertThat(restored.getFirst().getTaskIds()).hasSize(4);
                assertThat(restored.getLast().getContent()).isEqualTo(reply);
                for (ChatIntent current : List.of(ChatIntent.WEATHER, ChatIntent.RULES)) {
                    List<Message> history = h.taskHistory(h.task(current).taskId());
                    HistoryTurns.requirePaired(history);
                    assertThat(history).filteredOn(ToolResponseMessage.class::isInstance).allSatisfy(message ->
                            assertThat(((ToolResponseMessage) message).getResponses()).allSatisfy(response ->
                                    assertThat(response.name()).isEqualTo(current == ChatIntent.WEATHER ? "getWeatherByLatLon" : "searchKnowledgeBase")));
                }
                verify(h.rides, never()).prepareOrderCreation(any());
                verify(h.rides, never()).commitOrderCreation(any());
            } finally { weatherRelease.countDown(); rulesRelease.countDown(); }
        }
    }

    /** 查不到数据或没有实际查询证据时，文本回答不能驱动下单依赖。 */
    @Test
    void failedOrUnsupportedReadDoesNotStartDependentOrder() throws Exception {
        for (boolean noTool : List.of(false, true)) try (Harness h = new Harness()) {
            String text = "查天气再叫车";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.WEATHER, TaskAction.QUERY, "查北京天气", List.of()),
                    step(ChatIntent.ORDER, TaskAction.NEW, "叫车", List.of(0)))));
            if (noTool) h.responses(ChatIntent.WEATHER, new AssistantMessage("我猜今天晴"));
            else {
                h.responses(ChatIntent.WEATHER, weatherCall(), new AssistantMessage("天气暂不可用"));
                when(h.weather.getWeatherByLatLon(anyDouble(), anyDouble(), any())).thenReturn("工具未能获取天气");
            }
            List<AgentEvent> events = h.send(text, "failed_read", null, null, null);
            assertThat(status(h, "failed_read")).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(events).anySatisfy(event -> {
                assertThat(event.type()).isEqualTo("task_run");
                assertThat(event.payload()).isInstanceOf(TaskResult.class);
                TaskResult result = (TaskResult) event.payload();
                assertThat(result.intent()).isEqualTo(ChatIntent.ORDER);
                assertThat(result.reply()).contains("未执行");
            });
            assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
            verifyNoInteractions(h.rides);
        }
    }

    /** 保留真实规则工具的空结果与服务故障路径，两者均不能让依赖订单步骤开始。 */
    @Test
    void realKnowledgeBaseEmptyAndUnavailableResultsBlockDependentOrder() throws Exception {
        for (boolean unavailable : List.of(false, true)) try (Harness h = new Harness()) {
            String text = "查规则后再叫车";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.RULES, TaskAction.QUERY, "宠物乘车规则", List.of()),
                    step(ChatIntent.ORDER, TaskAction.NEW, "叫车", List.of(0)))));
            RagService service = mock(RagService.class);
            if (unavailable) when(service.search(anyString())).thenThrow(new IllegalStateException("模拟知识库不可用"));
            else when(service.search(anyString())).thenReturn(List.of());
            RagTool real = new RagTool(service, h.json);
            when(h.rag.searchKnowledgeBase(anyString(), any())).thenAnswer(invocation ->
                    real.searchKnowledgeBase(invocation.getArgument(0), invocation.getArgument(1)));
            h.responses(ChatIntent.RULES, calls(call("rules", "searchKnowledgeBase", "{\"queryStr\":\"宠物规则\"}")),
                    ruleSelection());
            h.send(text, "real_rules", null, null, null);
            assertThat(status(h, "real_rules")).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
            verify(service).search("宠物规则"); verifyNoInteractions(h.rides);
        }
    }

    /** 供应商未返回预警响应不是“没有预警”，保留真实天气工具路径验证失败不会驱动下单。 */
    @Test
    void unavailableAlertResponseIsNotEvidenceOfNoAlerts() throws Exception {
        try (Harness h = new Harness()) {
            String text = "查天气预警后再叫车";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.WEATHER, TaskAction.QUERY, "查天气预警", List.of()),
                    step(ChatIntent.ORDER, TaskAction.NEW, "叫车", List.of(0)))));
            QWeatherLifeService service = mock(QWeatherLifeService.class);
            when(service.currentWeatherAlerts(anyDouble(), anyDouble())).thenReturn(Optional.empty());
            CurWeatherTool real = new CurWeatherTool(); ReflectionTestUtils.setField(real, "qWeatherLifeService", service);
            when(h.weather.getWeatherAlertsByLatLon(anyDouble(), anyDouble(), any())).thenAnswer(invocation ->
                    real.getWeatherAlertsByLatLon(invocation.getArgument(0), invocation.getArgument(1), invocation.getArgument(2)));
            h.responses(ChatIntent.WEATHER, calls(call("alert", "getWeatherAlertsByLatLon", "{\"lat\":39.865,\"lon\":116.378}")),
                    new AssistantMessage("不能确认当前预警"));
            h.send(text, "alert_unavailable", null, null, null);
            assertThat(status(h, "alert_unavailable")).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
            verifyNoInteractions(h.rides);
        }
    }

    /** 子专家共享父请求的模型额度，循环不能各自取得一整份调用预算。 */
    @Test
    void parallelExpertsShareOneModelBudget() throws Exception {
        ChatMailboxProperties properties = new ChatMailboxProperties(); properties.setMaxModelCalls(3);
        try (Harness h = new Harness(properties)) {
            String text = "查天气规则再叫车";
            plan(h, text, readThenOrder()); reads(h);
            h.send(text, "budget", null, null, null);
            assertThat(status(h, "budget")).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.prompts).hasSize(2); // 分类一次、专家最多两次。
            assertThat(h.prompts).noneMatch(prompt -> intent(prompt) == ChatIntent.ORDER);
            verifyNoInteractions(h.rides);
        }
    }

    /** 已进入工具忽略中断时，终态可见但活动槽仍保留，其他聊天等待真实工具退出。 */
    @Test
    void cancellationWaitsForPhysicalToolExitBeforeReleasingActiveSlot() throws Exception {
        ChatMailboxProperties properties = new ChatMailboxProperties();
        properties.setWorkerThreads(1); properties.setMaxActiveRuns(1); properties.setHeartbeatSeconds(1);
        try (Harness h = new Harness(properties)) {
            String text = "查天气和规则";
            plan(h, text, new TaskPlan(readThenOrder().steps().subList(0, 2))); reads(h);
            CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
            when(h.weather.getWeatherByLatLon(anyDouble(), anyDouble(), any())).thenAnswer(invocation -> {
                started.countDown(); awaitIgnoringInterrupt(release); return "当前天气晴";
            });
            h.mailbox.enqueue("1", "chat", new ChatParamDTO(text, "slow", null, null, null), ChatMailboxStore.Kind.CHAT);
            try {
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                h.store.cancel("1", "slow");
                observe(h, "slow");
                assertThat(status(h, "slow")).isEqualTo(ChatMailboxStore.Status.INTERRUPTED);
                assertThat(h.store.blocked("chat")).isTrue();
                h.route("聊别的", ChatIntent.OTHER, TaskAction.QUERY, () -> null);
                h.responses(ChatIntent.OTHER, new AssistantMessage("可以继续对话"));
                h.mailbox.enqueue("1", "otherchat", new ChatParamDTO("聊别的", "next", null, null, null), ChatMailboxStore.Kind.CHAT);
                Thread.sleep(200);
                assertThat(status(h, "next")).isEqualTo(ChatMailboxStore.Status.QUEUED);
                release.countDown();
                observe(h, "next");
                assertThat(status(h, "next")).isEqualTo(ChatMailboxStore.Status.COMPLETED);
                waitUntil(() -> !h.store.blocked("chat"));
                assertThat(h.task(ChatIntent.WEATHER).quarantined()).isFalse();
            } finally { release.countDown(); }
        }
    }

    /** 循环、重复委派、多写和改写确认均在专家/工具执行前拒绝。 */
    @Test
    void invalidPlansAndRewrittenApprovalCannotReachExperts() throws Exception {
        try (Harness h = new Harness()) {
            List<TaskPlan> invalid = List.of(
                    new TaskPlan(List.of(step(ChatIntent.WEATHER, TaskAction.QUERY, "天气", List.of(1)), step(ChatIntent.RULES, TaskAction.QUERY, "规则", List.of(0)))),
                    new TaskPlan(List.of(step(ChatIntent.WEATHER, TaskAction.QUERY, "天气", List.of()), step(ChatIntent.WEATHER, TaskAction.QUERY, "其他天气", List.of()))),
                    new TaskPlan(List.of(step(ChatIntent.ORDER, TaskAction.NEW, "叫车", List.of()), step(ChatIntent.SUPPORT, TaskAction.QUERY, "创建工单", List.of(0)))),
                    new TaskPlan(List.of(step(ChatIntent.RULES, TaskAction.QUERY, "规则", List.of()), step(ChatIntent.ORDER, TaskAction.CONFIRM, "确认", List.of(0)))),
                    new TaskPlan(List.of(step(ChatIntent.RULES, TaskAction.QUERY, "规则", List.of()), step(ChatIntent.ORDER, TaskAction.NEW, "叫车", List.of()))),
                    new TaskPlan(List.of(step(ChatIntent.DAILY, TaskAction.NEW, "保存常用地点", List.of()), step(ChatIntent.WEATHER, TaskAction.QUERY, "天气", List.of()))),
                    new TaskPlan(List.of(step(ChatIntent.RULES, TaskAction.QUERY, "规则", List.of()), step(ChatIntent.ORDER, TaskAction.NEW, "叫车", List.of(0, 0)))));
            for (int index = 0; index < invalid.size(); index++) {
                String text = "查询规则并确认叫车" + index;
                plan(h, text, invalid.get(index)); h.send(text, "invalid_plan" + index, null, null, null);
                assertThat(status(h, "invalid_plan" + index)).isEqualTo(ChatMailboxStore.Status.FAILED);
            }
            assertThat(h.prompts).isEmpty();
            assertThat(h.store.tasks.list("1", "chat", 32)).isEmpty();
            verifyNoInteractions(h.rides, h.weather, h.rag);
        }
    }

    /** 任一子目标归属非法时整组绑定回滚，不留下半个协调任务或先执行合法步骤。 */
    @Test
    void foreignChildIdentityRollsBackWholeBinding() throws Exception {
        try (Harness h = new Harness()) {
            TaskContext foreign = h.store.database.quote("2", "other", "foreign");
            String text = "查天气和其他订单";
            plan(h, text, new TaskPlan(List.of(step(ChatIntent.WEATHER, TaskAction.QUERY, "天气", List.of()),
                    new TaskPlan.Step(ChatIntent.ORDER_QUERY, TaskAction.QUERY, foreign.taskId(), "订单详情", List.of()))));
            h.send(text, "foreign_child", null, null, null);
            assertThat(status(h, "foreign_child")).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.store.tasks.list("1", "chat", 32)).isEmpty();
            assertThat(h.store.database.history("chat")).isEmpty();
            assertThat(h.prompts).isEmpty();
        }
    }

    private static TaskPlan readThenOrder() {
        return new TaskPlan(List.of(step(ChatIntent.WEATHER, TaskAction.QUERY, "查北京南站天气", List.of()),
                step(ChatIntent.RULES, TaskAction.QUERY, "查专车携带宠物规则", List.of()),
                step(ChatIntent.ORDER, TaskAction.NEW, "准备从南门到北京南站的订单", List.of(0, 1))));
    }
    private static TaskPlan.Step step(ChatIntent intent, TaskAction action, String text, List<Integer> dependencies) {
        return new TaskPlan.Step(intent, action, null, text, dependencies);
    }
    private static void plan(Harness h, String text, TaskPlan plan) throws Exception { h.rawRoutes.put(text, h.json.writeValueAsString(plan)); }
    private static void reads(Harness h) {
        h.responses(ChatIntent.WEATHER, weatherCall(), new AssistantMessage("当前天气晴"));
        h.responses(ChatIntent.RULES, calls(call("rules", "searchKnowledgeBase", "{\"queryStr\":\"宠物乘车规则\"}")), ruleSelection("test_rule"));
    }
    private static AssistantMessage weatherCall() { return calls(call("weather", "getWeatherByLatLon", "{\"lat\":39.865,\"lon\":116.378}")); }
    private static AssistantMessage estimateCall() { return calls(call("estimate", "estimatePrice", "{\"startLng\":116.3,\"startLat\":39.8,\"endLng\":116.4,\"endLat\":39.9}")); }
    private static ChatIntent intent(Prompt prompt) {
        return ((AgentRun) ((OpenAiChatOptions) prompt.getOptions()).getToolContext()
                .get(com.fancy.taxiagent.constant.ToolContextKeyConstants.AGENT_RUN)).task().intent();
    }
    private static ChatMailboxStore.Status status(Harness h, String id) { return h.store.find("1", id).orElseThrow().status(); }
    private static List<AgentEvent> observe(Harness h, String id) { return h.mailbox.observe("1", id, 0).collectList().block(Duration.ofSeconds(10)); }
    private static boolean childCompleted(Harness h, String id, ChatIntent intent) {
        return h.store.page("1", id, 0, 256).events().stream().map(ChatMailboxStore.Event::value)
                .anyMatch(event -> event.payload() instanceof TaskResult result && result.intent() == intent
                        && result.status() == ChatMailboxStore.Status.COMPLETED);
    }
    /** 测试等待都有期限，工具仅在验证取消时模拟忽略中断。 */
    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (latch.getCount() != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new AssertionError("测试工具未及时释放");
                try { if (!latch.await(remaining, TimeUnit.NANOSECONDS)) throw new AssertionError("测试工具等待超时"); }
                catch (InterruptedException stopped) { interrupted = true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
    private static void waitUntil(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new AssertionError("等待业务状态超时");
            Thread.sleep(10);
        }
    }
}
