/** 第一阶段对话回归：保留真实路由、四类 Agent、订单工具、上下文和邮箱，仅替换模型、存储及外部业务服务。 */
package com.fancy.taxiagent.execution;

import com.fancy.taxiagent.agentbase.amap.service.AmapRouteService;
import com.fancy.taxiagent.agentbase.chatinfo.ChatManager;
import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.agentbase.rag.RagService;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.tool.*;
import com.fancy.taxiagent.agents.*;
import com.fancy.taxiagent.config.*;
import com.fancy.taxiagent.domain.dto.*;
import com.fancy.taxiagent.domain.entity.ChatContextSnapshot;
import com.fancy.taxiagent.domain.vo.EstRouteVO;
import com.fancy.taxiagent.mapper.ChatToolResponseMapper;
import com.fancy.taxiagent.service.*;
import com.fancy.taxiagent.service.base.*;
import com.fancy.taxiagent.service.impl.ChatServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatTaskRoutingTest {
    /** 规则文本在来源核验前不流出；检索前的猜测和检索后的伪造说明均不能进入回复或历史。 */
    @Test
    void unsupportedRuleTextCannotLeakBeforeOrAfterRetrieval() {
        try (Harness h = new Harness()) {
            String question = "司机接单后可以取消吗？", unsupported = "司机接单后可以免费取消，没有影响。";
            h.route(question, ChatIntent.RULES, TaskAction.QUERY, () -> null);
            h.responses(AssistantMessage.builder().content(unsupported)
                            .toolCalls(List.of(call("rules", "searchKnowledgeBase", "{\"queryStr\":\"取消规则\"}"))).build(), ruleSelection());
            List<AgentEvent> events = h.send(question, "guarded_rules", null, null, null);
            assertThat(events).filteredOn(event -> "message".equals(event.type())).extracting(event -> event.payload().toString())
                    .allMatch(text -> !text.contains(unsupported)).anyMatch(text -> text.contains("不能确认相关规则"));
            assertThat(h.taskHistory(h.task(ChatIntent.RULES).taskId())).filteredOn(AssistantMessage.class::isInstance)
                    .extracting(Message::getText).noneMatch(text -> text != null && text.contains(unsupported));

            h.responses(calls(call("rules_again", "searchKnowledgeBase", "{\"queryStr\":\"取消规则\"}")),
                    new AssistantMessage("{\"sourceIds\":[],\"answer\":\"" + unsupported + "\"}"));
            events = h.send(question, "invalid_rule_answer", null, null, null);
            assertThat(h.store.find("1", "invalid_rule_answer").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(events).noneMatch(event -> "message".equals(event.type()) && event.payload().toString().contains(unsupported));
        }
    }

    /** 补参数中的“确认”继续形成报价；普通聊天确认只展示报价，正式创建仍需当前卡片授权。 */
    @Test
    void confirmationWhileFillingSlotsDoesNotRequireAnUnissuedQuote() throws Exception {
        try (Harness h = new Harness()) {
            Map<String, String> partial = new LinkedHashMap<>(parameters("电子科技大学清水河校区", "北京大学"));
            partial.remove("VEHICLE_TYPE"); partial.remove("IS_EXPEDITED");
            h.route("我要打车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(calls(call("save_partial", "saveNewOrderParam", h.json.writeValueAsString(Map.of("params", Map.of("slots", partial))))),
                    new AssistantMessage("请补充车型和是否加急。"));
            h.send("我要打车", "partial", null, null, null);
            ChatTask draft = h.order();
            assertThat(draft.confirmationId()).isNull();

            String feedback = "快车，要加急，确认继续";
            // 重现真实分类器误把补参数标成 CONFIRM，仍由服务端按实际草稿阶段决定行为。
            h.route(feedback, ChatIntent.ORDER, TaskAction.CONFIRM, draft::taskId);
            h.responses(quote(h.json, "completed_slots", Map.of("VEHICLE_TYPE", "1", "IS_EXPEDITED", "1")));
            List<AgentEvent> events = h.send(feedback, "completed_slots", null, null, null);
            assertThat(events).noneMatch(event -> "error".equals(event.type()));
            assertThat(h.order().state()).containsEntry("VEHICLE_TYPE", "1").containsEntry("IS_EXPEDITED", "1");
            assertThat(h.order().status()).isEqualTo(ChatTask.Status.WAITING_CONFIRMATION);
            assertThat(h.order().approvedRevision()).isNull();
            ChatTask quoted = h.order();

            int sequence = 0;
            for (String text : List.of("确认", "我确认订单", "我确认了呀")) {
                h.route(text, ChatIntent.ORDER, TaskAction.CONFIRM, draft::taskId);
                var shown = h.send(text, "plain_" + sequence++, null, null, null);
                assertThat(shown).noneMatch(event -> "error".equals(event.type()));
                assertThat(shown).anyMatch(event -> "confirm".equals(event.type()));
                assertThat(h.order()).isEqualTo(quoted);
            }
            verifyNoInteractions(h.rides);

            String mixed = "快车，要加急，确认下单";
            h.route(mixed, ChatIntent.ORDER, TaskAction.CONFIRM, draft::taskId);
            h.send(mixed, "mixed_approval", quoted.confirmationId(), draft.taskId(), null);
            assertThat(h.store.find("1", "mixed_approval").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.order()).isEqualTo(quoted);
            verifyNoInteractions(h.rides);

            h.responses(calls(call("ready", "markOrderReadyForCreate", "{}"), call("create", "createOrder", "{}")));
            h.send("确认下单", "approved", quoted.confirmationId(), draft.taskId(), null);
            assertThat(h.order().status()).isEqualTo(ChatTask.Status.COMPLETED);
            verify(h.rides).commitOrderCreation(any());
        }
    }

    /** 模型参数错误在派发前拒绝，不写草稿或隔离会话；随后规范参数能继续到待确认报价。 */
    @Test
    void malformedOrderArgumentsCanBeCorrectedWithoutQuarantiningTheChat() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(calls(call("numeric", "saveNewOrderParam", "{\"params\":{\"slots\":{\"VEHICLE_TYPE\":1}}}"),
                    call("alias", "saveNewOrderParam", "{\"params\":{\"slots\":{\"START_NAME\":\"南门\"}}}"),
                    call("range", "saveNewOrderParam", "{\"params\":{\"slots\":{\"START_LAT\":\"91\"}}}"),
                    call("old_shape", "saveNewOrderParam", "{\"slots\":{\"START_ADDRESS\":\"南门\"}}"),
                    call("route_type", "getEstRouteAndPrice", "{\"noRoute\":\"false\"}")),
                    new AssistantMessage("请按参数定义补充行程"));
            var rejected = h.send("叫车", "bad_params", null, null, null);
            assertThat(rejected).noneMatch(event -> "error".equals(event.type()));
            ChatTask task = h.order();
            assertThat(task.state()).isEmpty();
            assertThat(task.quarantined()).isFalse();
            assertThat(h.store.blocked("chat")).isFalse();
            assertThat(h.taskHistory(task.taskId())).filteredOn(ToolResponseMessage.class::isInstance)
                    .anySatisfy(message -> assertThat(((ToolResponseMessage) message).getResponses())
                            .allSatisfy(response -> assertThat(response.responseData()).contains("未执行")));
            verifyNoInteractions(h.rides);
            h.route("补充正确行程", ChatIntent.ORDER, TaskAction.CONTINUE, task::taskId);
            h.responses(quote(h.json, "corrected", parameters("南门", "北京南站")));
            h.send("补充正确行程", "corrected", null, task.taskId(), null);
            assertThat(h.order().status()).isEqualTo(ChatTask.Status.WAITING_CONFIRMATION);
            assertThat(h.order().quarantined()).isFalse();
            assertThat(h.order().state()).containsEntry("START_ADDRESS", "南门");
        }
    }

    /** 已进入业务创建调用后的异常不能按参数错误恢复，仍需隔离并核对稳定创建身份。 */
    @Test
    void backendCreationFailureStillQuarantinesTheChat() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "creation_quote", parameters("南门", "北京南站")));
            h.send("叫车", "creation_quote", null, null, null);
            ChatTask task = h.order();
            when(h.rides.commitOrderCreation(any())).thenThrow(new IllegalStateException("模拟创建结果未知"));
            h.responses(calls(call("ready", "markOrderReadyForCreate", "{}"), call("create", "createOrder", "{}")));
            h.send("确认", "unknown_creation", task.confirmationId(), task.taskId(), null);
            assertThat(h.store.find("1", "unknown_creation").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.store.blocked("chat")).isTrue();
            assertThat(h.order().quarantined()).isTrue();
            verify(h.rides).commitOrderCreation(any());
        }
    }
    /** 新原文证据能进入规则专家的有界工具视图，待确认订单不会被知识检索消费。 */
    @Test
    void documentEvidenceReachesAgentWithCitationWhileOrderWaits() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "doc_quote", parameters("南门", "北京南站")));
            h.send("叫车", "doc_quote", null, null, null);
            RagService search = mock(RagService.class);
            String documentId = "c2a7de40-43a1-4b11-a1b0-b31f7c84e3a8";
            when(search.search(anyString())).thenReturn(List.of(new com.fancy.taxiagent.domain.dto.RagSearchHit(
                    com.fancy.taxiagent.domain.dto.RagSearchHit.Kind.DOCUMENT, documentId + ":1:0",
                    "宠物需要装在容器中。".repeat(100), 0.03,
                    Map.of("documentId", documentId, "fileName", "乘车规则.md", "title", "乘车规则",
                            "section", "宠物", "startLine", 12, "endLine", 18))));
            RagTool actual = new RagTool(search, h.json);
            when(h.rag.searchKnowledgeBase(anyString(), any())).thenAnswer(call -> actual.searchKnowledgeBase(call.getArgument(0), call.getArgument(1)));
            h.route("能带宠物吗", ChatIntent.RULES, TaskAction.QUERY, () -> null);
            h.responses(calls(call("doc_rules", "searchKnowledgeBase", "{\"queryStr\":\"宠物乘车规则\"}")), ruleSelection(documentId + ":1:0"));
            h.send("能带宠物吗", "doc_rules", null, null, null);
            Prompt model = h.prompts.getLast();
            assertThat(model.getInstructions()).filteredOn(ToolResponseMessage.class::isInstance).anySatisfy(message ->
                    assertThat(((ToolResponseMessage) message).getResponses().getFirst().responseData())
                            .contains("乘车规则.md", "行 12-18", documentId, "getToolResponse"));
            assertThat(h.order().confirmationId()).isEqualTo("doc_quote");
            verifyNoInteractions(h.rides);
        }
    }
    /** 报价等待期间跨意图查询保留原确认，专家历史和 schema 均只包含本任务允许的内容。 */
    @Test
    void weatherRulesAndAcknowledgementKeepOrderConfirmationAndIsolatedHistory() {
        try (Harness h = new Harness()) {
            h.route("叫车去北京南站", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q1", parameters("南门", "北京南站")));
            h.send("叫车去北京南站", "quote", null, null, null);
            ChatTask order = h.order();
            h.route("那里天气怎样", ChatIntent.WEATHER, TaskAction.QUERY, order::taskId);
            h.responses(calls(call("weather", "getWeatherByLatLon", "{\"lat\":39.865,\"lon\":116.378}"),
                    call("forbidden", "createNewPOI", "{}")), new AssistantMessage("北京南站天气晴"));
            h.send("那里天气怎样", "weather", null, null, "ORDER");
            Prompt weather = h.prompts.get(1);
            assertThat(weather.getInstructions()).filteredOn(SystemMessage.class::isInstance).extracting(Message::getText)
                    .anyMatch(text -> text.contains(order.taskId()) && text.contains("北京南站") && text.contains("39.865"));
            assertThat(historyTexts(weather)).containsExactly("那里天气怎样");
            assertThat(callbackNames(weather)).contains("getWeatherByLatLon").doesNotContain("createNewPOI", "createOrder", "notifyUser");
            verify(h.userPOI, never()).createNewPOI(any(), any(), any(), any(), any(), any());
            verify(h.weather).getWeatherByLatLon(eq(39.865), eq(116.378), any());
            h.route("专车能带宠物吗", ChatIntent.RULES, TaskAction.QUERY, () -> null);
            h.responses(calls(call("rules", "searchKnowledgeBase", "{\"queryStr\":\"专车携带宠物规则\"}"),
                    call("ticket", "createTicket", "{}")), ruleSelection("test_rule"));
            h.send("专车能带宠物吗", "rules", null, null, null);
            Prompt rules = h.prompts.get(3);
            assertThat(historyTexts(rules)).containsExactly("专车能带宠物吗");
            assertThat(callbackNames(rules)).containsExactlyInAnyOrder("searchKnowledgeBase", "getTaskFacts", "getToolResponse");
            verifyNoInteractions(h.tickets);
            h.responses(new AssistantMessage("需要时可以继续询问"));
            h.send("好的", "ack", null, null, null);
            assertThat(h.order().confirmationId()).isEqualTo("quote");
            assertThat(h.order().status()).isEqualTo(ChatTask.Status.WAITING_CONFIRMATION);
            assertThat(h.order().approvedRevision()).isNull();
            assertThat(h.store.tasks.restorableChat("1")).isEqualTo("chat");
            verify(h.rides, never()).commitOrderCreation(any());
            List<Message> orderHistory = h.taskHistory(order.taskId());
            assertThat(orderHistory).filteredOn(UserMessage.class::isInstance).extracting(Message::getText)
                    .containsExactly("叫车去北京南站");
            assertThat(orderHistory).noneMatch(message -> Objects.toString(message.getText(), "").contains("天气怎样"));
            assertThat(h.store.database.history("chat")).filteredOn(UserMessage.class::isInstance).extracting(Message::getText)
                    .containsExactly("叫车去北京南站", "那里天气怎样", "专车能带宠物吗", "好的");
            assertThatCode(() -> HistoryTurns.requirePaired(h.taskHistory(h.task(ChatIntent.WEATHER).taskId()))).doesNotThrowAnyException();
            assertThatCode(() -> HistoryTurns.requirePaired(h.taskHistory(h.task(ChatIntent.RULES).taskId()))).doesNotThrowAnyException();
        }
    }

    /** 修改后只允许最新报价创建一次，创建只结束任务；原聊天可查真实订单并再建独立订单。 */
    @Test
    void updatedQuoteCreatesOnceThenSameChatQueriesAndStartsAnIndependentOrder() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q1", parameters("南门", "北京南站")));
            h.send("叫车", "quote", null, null, null);
            ChatTask first = h.order();
            h.route("起点改成北门", ChatIntent.ORDER, TaskAction.UPDATE, first::taskId);
            h.responses(quote(h.json, "q2", Map.of("START_ADDRESS", "北门", "START_LAT", "39.91", "START_LNG", "116.41")));
            h.send("起点改成北门", "changed", null, first.taskId(), null);
            assertThat(h.order().confirmationId()).isEqualTo("changed");
            assertThat(h.order().state()).containsEntry("START_ADDRESS", "北门");
            assertThatThrownBy(() -> h.send("确认", "old", "quote", first.taskId(), null)).isInstanceOf(MailboxException.class);
            h.responses(calls(call("mark", "markOrderReadyForCreate", "{}"), call("create", "createOrder", "{}"),
                    call("duplicate", "createOrder", "{}")), new AssistantMessage("订单已创建"));
            h.send("确认这单", "accept", "changed", first.taskId(), null);
            ChatTask completed = h.order();
            assertThat(completed.status()).isEqualTo(ChatTask.Status.COMPLETED);
            assertThat(completed.orderId()).isEqualTo("1001");
            verify(h.rides).prepareOrderCreation(argThat(input -> input.getStartAddress().equals("北门") && input.getUserId().equals("1")));
            verify(h.chats, never()).lockChat(anyString());
            assertThatCode(() -> HistoryTurns.requirePaired(h.taskHistory(first.taskId()))).doesNotThrowAnyException();
            h.route("司机到哪里了", ChatIntent.ORDER_QUERY, TaskAction.QUERY, first::taskId);
            h.responses(calls(call("facts", "getTaskFacts", "{}"), call("detail", "searchOrderById", "{\"orderId\":\"1001\"}")),
                    new AssistantMessage("司机正在前往上车点"));
            h.send("司机到哪里了", "detail", null, null, null);
            verify(h.orderSearch).searchOrderById(eq("1001"), argThat(context ->
                    context.getContext().get(com.fancy.taxiagent.constant.ToolContextKeyConstants.USER_ID).equals("1")));
            Prompt query = h.prompts.get(h.prompts.size() - 2);
            assertThat(query.getInstructions()).filteredOn(SystemMessage.class::isInstance).extracting(Message::getText)
                    .anyMatch(text -> text.contains("\"orderId\":\"1001\""));
            assertThat(historyTexts(query)).containsExactly("司机到哪里了");
            h.route("再叫一辆去北站", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q3", parameters("东门", "北站")));
            h.send("再叫一辆去北站", "second", null, null, null);
            ChatTask second = h.order();
            assertThat(second.taskId()).isNotEqualTo(first.taskId());
            assertThat(second.state()).containsEntry("START_ADDRESS", "东门").containsEntry("END_ADDRESS", "北站");
            assertThat(second.approvedRevision()).isNull();
            assertThat(second.confirmationId()).isEqualTo("second");
            assertThat(historyTexts(h.prompts.getLast())).containsExactly("再叫一辆去北站");
            assertThat(h.taskHistory(second.taskId())).allSatisfy(message ->
                    assertThat(message.getMetadata()).containsEntry(TaskMessages.TASK_ID, second.taskId()));
            verify(h.rides, times(1)).commitOrderCreation(any());
        }
    }

    /** 继续或查看待确认草稿保留原调用组，界面重新取得同一确认身份，不调用专家补造反馈。 */
    @Test
    void viewingWaitingDraftReusesConfirmationWithoutInterruptingToolPair() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q", parameters("南门", "北京南站")));
            h.send("叫车", "quote", null, null, null);
            ChatTask order = h.order();
            List<Message> before = h.taskHistory(order.taskId());
            h.route("继续这单", ChatIntent.ORDER, TaskAction.CONTINUE, order::taskId);
            List<AgentEvent> events = h.send("继续这单", "view", null, order.taskId(), null);
            assertThat(events).filteredOn(event -> event.type().equals("confirm")).hasSize(1);
            assertThat(events).filteredOn(event -> event.type().equals("task")).anySatisfy(event ->
                    assertThat(((Map<?, ?>) event.payload()).get("confirmationId")).isEqualTo("quote"));
            assertThat(h.taskHistory(order.taskId())).containsExactlyElementsOf(before);
            assertThat(h.prompts).hasSize(1);
            assertThat(h.order().confirmationId()).isEqualTo("quote");
            assertThat(h.store.tasks.restorableChat("1")).isEqualTo("chat");
            List<AgentEvent> query = h.send("查看当前下单草稿", "query_view", null, order.taskId(), "ORDER_QUERY");
            assertThat(query).filteredOn(event -> event.type().equals("confirm")).hasSize(1);
            assertThat(h.order()).isEqualTo(order);
            assertThat(h.taskHistory(order.taskId())).containsExactlyElementsOf(before);
            assertThat(h.prompts).hasSize(1);
            verify(h.classifier, times(2)).call(any(Prompt.class));
            verifyNoInteractions(h.rides);
        }
    }

    /** 查看待补参数草稿只返回真实缺项，不发布没有路线和价格的确认卡。 */
    @Test
    void viewingIncompleteDraftDoesNotInventQuoteOrConsumeOrderHistory() {
        try (Harness h = new Harness()) {
            h.route("我想叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(new AssistantMessage("请提供出发地和目的地"));
            h.send("我想叫车", "incomplete", null, null, null);
            ChatTask order = h.order();
            List<Message> before = h.taskHistory(order.taskId());
            List<AgentEvent> events = h.send("查看当前下单草稿", "incomplete_view", null, order.taskId(), "ORDER_QUERY");
            assertThat(events).noneMatch(event -> event.type().equals("confirm"));
            assertThat(events).filteredOn(event -> event.type().equals("message")).extracting(event -> event.payload().toString())
                    .anyMatch(text -> text.contains("出发地待补充") && text.contains("尚未创建订单"));
            assertThat(h.order()).isEqualTo(order);
            assertThat(h.taskHistory(order.taskId())).containsExactlyElementsOf(before);
            verifyNoInteractions(h.rides);
        }
    }

    /** 日常询价的模型 schema 与实际派发均禁止保存地点和创建订单，只调用只读估价工具。 */
    @Test
    void dailyQueryCannotExecutePoiOrOrderWrites() {
        try (Harness h = new Harness()) {
            h.route("只问车费", ChatIntent.DAILY, TaskAction.QUERY, () -> null);
            when(h.dailyTool.estimatePrice(anyDouble(), anyDouble(), anyDouble(), anyDouble(), any())).thenReturn("预估车费约 30 元");
            h.responses(calls(call("estimate", "estimatePrice", "{\"startLng\":116.3,\"startLat\":39.8,\"endLng\":116.4,\"endLat\":39.9}"),
                    call("forbidden_poi", "createNewPOI", "{}"), call("forbidden_order", "createOrder", "{}")), new AssistantMessage("预估车费约 30 元"));
            h.send("只问车费", "daily_query", null, null, null);
            assertThat(callbackNames(h.prompts.getFirst())).contains("estimatePrice", "estimateBufferTime", "geo")
                    .doesNotContain("createNewPOI", "createOrder", "notifyUser");
            verify(h.dailyTool).estimatePrice(eq(116.3), eq(39.8), eq(116.4), eq(39.9), any());
            verifyNoInteractions(h.userPOI, h.rides);
            assertThat(h.store.tasks.list("1", "chat", 32)).noneMatch(task -> task.intent() == ChatIntent.ORDER);
            assertThat(h.store.blocked("chat")).isFalse();
        }
    }

    /** 编号段生成的短订单号仍可明确查询，当前待确认草稿不能覆盖该请求。 */
    @Test
    void shortOrderIdQueryIsNotReplacedByWaitingDraft() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q", parameters("南门", "北京南站")));
            h.send("叫车", "quote", null, null, null);
            h.route("查看订单1的司机位置", ChatIntent.ORDER_QUERY, TaskAction.QUERY, () -> null);
            h.responses(calls(call("detail", "searchOrderById", "{\"orderId\":\"1\"}")), new AssistantMessage("司机正在前往上车点"));
            h.send("查看订单1的司机位置", "short_id", null, null, null);
            verify(h.orderSearch).searchOrderById(eq("1"), any());
            assertThat(h.order().status()).isEqualTo(ChatTask.Status.WAITING_CONFIRMATION);
            assertThat(h.order().confirmationId()).isEqualTo("quote");
            verifyNoInteractions(h.rides);
        }
    }

    /** 明确取消只结束草稿并补齐原待确认调用，新订单可使用独立任务继续。 */
    @Test
    void cancellingDraftClosesItsPendingCallAndAllowsANewOrder() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q1", parameters("南门", "北京南站")));
            h.send("叫车", "quote", null, null, null);
            ChatTask first = h.order();
            h.route("不叫车了", ChatIntent.ORDER, TaskAction.CANCEL, first::taskId);
            h.send("不叫车了", "cancel", null, first.taskId(), null);
            assertThat(h.order().status()).isEqualTo(ChatTask.Status.CANCELLED);
            assertThat(h.order().confirmationId()).isNull();
            assertThat(h.prompts).hasSize(1);
            assertThatCode(() -> HistoryTurns.requirePaired(h.taskHistory(first.taskId()))).doesNotThrowAnyException();
            verify(h.rides, never()).commitOrderCreation(any());
            h.route("重新叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q2", parameters("东门", "北站")));
            h.send("重新叫车", "new_order", null, null, null);
            assertThat(h.order().taskId()).isNotEqualTo(first.taskId());
            assertThat(h.order().confirmationId()).isEqualTo("new_order");
        }
    }

    /** 反馈日志失败时真实事务回滚，原确认仍可重试，不能把回滚反馈保存为已同意事实。 */
    @Test
    void feedbackRollbackPreservesOriginalConfirmationAndAllowsNewRequest() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q", parameters("南门", "北京南站")));
            h.send("叫车", "quote", null, null, null);
            ChatTask order = h.order();
            List<Message> before = h.taskHistory(order.taskId());
            h.failFeedback = true;
            h.send("确认", "failed", "quote", order.taskId(), null);
            assertThat(h.store.find("1", "failed").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.order().confirmationId()).isEqualTo("quote");
            assertThat(h.order().approvedRevision()).isNull();
            assertThat(h.order().quarantined()).isFalse();
            assertThat(h.taskHistory(order.taskId())).containsExactlyElementsOf(before);
            h.responses(calls(call("mark", "markOrderReadyForCreate", "{}"), call("create", "createOrder", "{}")),
                    new AssistantMessage("订单已创建"));
            h.send("确认", "retry", "quote", order.taskId(), null);
            assertThat(h.order().status()).isEqualTo(ChatTask.Status.COMPLETED);
            verify(h.rides).commitOrderCreation(any());
        }
    }

    /** 提交结果未知不能自动再保存反馈或继续创建，任务和聊天均保持隔离。 */
    @Test
    void unknownFeedbackCommitKeepsTaskQuarantined() {
        try (Harness h = new Harness()) {
            h.route("叫车", ChatIntent.ORDER, TaskAction.NEW, () -> null);
            h.responses(quote(h.json, "q", parameters("南门", "北京南站")));
            h.send("叫车", "quote", null, null, null);
            ChatTask order = h.order();
            h.unknownFeedbackCommit = true;
            h.send("确认", "unknown", "quote", order.taskId(), null);
            assertThat(h.store.find("1", "unknown").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThat(h.store.blocked("chat")).isTrue();
            assertThat(h.order().quarantined()).isTrue();
            verify(h.rides, never()).commitOrderCreation(any());
            assertThatThrownBy(() -> h.send("确认", "retry", "quote", order.taskId(), null)).isInstanceOf(MailboxException.class);
        }
    }

    /** 模型路由 JSON、提示标签与任务身份都不是权限来源，非法结果在专家调用前结束。 */
    @Test
    void malformedRoutesAndForeignTaskHintsCannotReachExperts() {
        try (Harness h = new Harness()) {
            List<String> malformed = List.of("null", "[]", "{\"intent\":1,\"action\":\"QUERY\"}",
                    "{\"intent\":\"WEATHER\",\"action\":\"QUERY\",\"taskId\":{}}",
                    "{\"intent\":\"WEATHER\",\"action\":\"QUERY\",\"extra\":true}",
                    "{\"intent\":\"WEATHER\",\"intent\":\"ORDER\",\"action\":\"QUERY\"}",
                    "{\"intent\":\"WEATHER\",\"action\":\"QUERY\"} {}",
                    "{\"intent\":\"ORDER\",\"action\":\"CONFIRM\",\"taskId\":null}");
            for (int index = 0; index < malformed.size(); index++) {
                String text = "路由输入" + index;
                h.rawRoutes.put(text, malformed.get(index));
                h.send(text, "invalid" + index, null, null, "ORDER");
                assertThat(h.store.find("1", "invalid" + index).orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            }
            TaskContext foreign = h.store.database.quote("2", "other", "foreign");
            h.route("询问天气", ChatIntent.WEATHER, TaskAction.QUERY, foreign::taskId);
            h.send("询问天气", "foreign_model", null, null, null);
            assertThat(h.store.find("1", "foreign_model").orElseThrow().status()).isEqualTo(ChatMailboxStore.Status.FAILED);
            assertThatThrownBy(() -> h.send("询问天气", "foreign_hint", null, foreign.taskId(), null)).isInstanceOf(MailboxException.class);
            assertThat(h.prompts).isEmpty();
            verify(h.rides, never()).commitOrderCreation(any());
        }
    }

    static Map<String, String> parameters(String start, String end) {
        return Map.of("START_ADDRESS", start, "START_LAT", "39.9", "START_LNG", "116.4", "END_ADDRESS", end,
                "END_LAT", "39.865", "END_LNG", "116.378", "VEHICLE_TYPE", "1", "IS_RESERVATION", "0", "IS_EXPEDITED", "0");
    }
    static AssistantMessage quote(ObjectMapper json, String suffix, Map<String, String> params) {
        try {
            return calls(call("save_" + suffix, "saveNewOrderParam", json.writeValueAsString(Map.of("params", Map.of("slots", params)))),
                    call("ready_" + suffix, "isNewOrderReady", "{}"), call("price_" + suffix, "getEstRouteAndPrice", "{\"noRoute\":false}"),
                    call("confirm", "notifyUser", "{}"));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new AssertionError(invalid); }
    }
    static AssistantMessage.ToolCall call(String id, String name, String args) {
        return new AssistantMessage.ToolCall(id, "function", name, args);
    }
    static AssistantMessage calls(AssistantMessage.ToolCall... calls) {
        return AssistantMessage.builder().content("").toolCalls(List.of(calls)).build();
    }
    /** 检索替身返回与真实 RAG 相同的来源结构，正文只能由规则证据渲染器选取。 */
    static String ruleEvidence(String content) {
        try {
            return new ObjectMapper().writeValueAsString(Map.of("hits", List.of(Map.of("kind", "QA", "id", "test_rule",
                    "content", content, "source", Map.of("groupId", "test_rules", "question", "宠物乘车规则")))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new AssertionError(invalid); }
    }
    static AssistantMessage ruleSelection(String... ids) {
        try { return new AssistantMessage(new ObjectMapper().writeValueAsString(Map.of("sourceIds", List.of(ids)))); }
        catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new AssertionError(invalid); }
    }
    private static List<String> historyTexts(Prompt prompt) {
        return prompt.getInstructions().stream().filter(UserMessage.class::isInstance).map(Message::getText).toList();
    }
    private static List<String> callbackNames(Prompt prompt) {
        return ((OpenAiChatOptions) prompt.getOptions()).getToolCallbacks().stream().map(callback -> callback.getToolDefinition().name()).toList();
    }

    /** 真实执行链共用权威任务夹具；模型响应仅规定每轮决策，不替代订单和确认规则。 */
    static final class Harness implements AutoCloseable {
        final ObjectMapper json = new ObjectMapper();
        final ChatMailboxTestStore store = new ChatMailboxTestStore();
        final ChatModel classifier = mock(ChatModel.class);
        final ChatModel experts = mock(ChatModel.class);
        final ChatManager chats = mock(ChatManager.class);
        final MessageMemory memory = mock(MessageMemory.class);
        final RideOrderService rides = mock(RideOrderService.class);
        final OrderSearchTool orderSearch = mock(OrderSearchTool.class);
        final CurWeatherTool weather = mock(CurWeatherTool.class);
        final DailyTool dailyTool = mock(DailyTool.class);
        final UserPOITool userPOI = mock(UserPOITool.class);
        final TicketTool tickets = mock(TicketTool.class);
        final RagTool rag = mock(RagTool.class);
        final Map<String, Supplier<TaskDecision>> routes = new ConcurrentHashMap<>();
        final Map<String, String> rawRoutes = new ConcurrentHashMap<>();
        final Queue<AssistantMessage> outputs = new ConcurrentLinkedQueue<>();
        final Map<ChatIntent, Queue<AssistantMessage>> childOutputs = new ConcurrentHashMap<>();
        final List<Prompt> prompts = new CopyOnWriteArrayList<>();
        final ScheduledExecutorService schedule = Executors.newScheduledThreadPool(2);
        final ExecutorService workers = Executors.newFixedThreadPool(2);
        final ExecutorService childWorkers = new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(64));
        final ChatMailbox mailbox;
        boolean failFeedback;
        boolean unknownFeedbackCommit;

        @SuppressWarnings("unchecked")
        Harness() {
            this(new ChatMailboxProperties());
        }

        @SuppressWarnings("unchecked")
        Harness(ChatMailboxProperties mailboxProperties) {
            ChatContextProperties properties = new ChatContextProperties(); properties.afterPropertiesSet();
            ContextTokenBudget budget = new ContextTokenBudget(properties);
            PreferenceStore preferences = mock(PreferenceStore.class);
            when(preferences.context(anyString())).thenReturn("");
            ContextSnapshotStore snapshots = mock(ContextSnapshotStore.class);
            when(snapshots.loadTask(any())).thenAnswer(invocation -> {
                TaskContext task = invocation.getArgument(0);
                return ChatContextSnapshot.builder().chatId(task.chatId()).taskId(task.taskId()).coveredMessageId(0L).revision(0L).summaryJson("").build();
            });
            var generator = new ContextSummaryGenerator(properties, budget,
                    new MemoryModelClient(mock(ChatModel.class), properties, budget), json, new MessageParser());
            ContextBuilder context = new ContextBuilder(properties, budget, new ToolResultView(properties, budget), memory,
                    new DynamicContextProvider(mock(UserService.class), store.tasks), json, snapshots,
                    new ContextCompactor(properties, budget, snapshots, generator), preferences, store.tasks);
            when(memory.save(anyString(), anyString(), anyList())).thenAnswer(invocation -> {
                List<Message> pending = invocation.getArgument(2);
                boolean feedback = pending.stream().anyMatch(message -> Boolean.TRUE.equals(message.getMetadata().get("userFeedback")));
                if (feedback && failFeedback) { failFeedback = false; throw new IllegalStateException("模拟反馈日志失败"); }
                if (feedback && unknownFeedbackCommit) { unknownFeedbackCommit = false; store.database.manager.failNextCommit = true; }
                return store.database.save(invocation.getArgument(1), pending);
            });
            when(memory.get(anyString(), anyString(), anyInt())).thenAnswer(invocation -> {
                List<Message> history = store.database.history(invocation.getArgument(1));
                return history.subList(Math.max(0, history.size() - invocation.<Integer>getArgument(2)), history.size());
            });
            when(classifier.call(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                String text = json.readTree(prompt.getInstructions().getLast().getText()).path("currentMessage").textValue();
                String output = rawRoutes.get(text);
                if (output == null) output = json.writeValueAsString(TaskPlan.single(Objects.requireNonNull(routes.get(text), "未设定路由：" + text).get(), text));
                return new ChatResponse(List.of(new Generation(new AssistantMessage(output))));
            });
            when(experts.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                prompts.add(prompt);
                var toolContext = ((OpenAiChatOptions) prompt.getOptions()).getToolContext();
                AgentRun run = toolContext == null ? null : (AgentRun) toolContext
                        .get(com.fancy.taxiagent.constant.ToolContextKeyConstants.AGENT_RUN);
                ChatIntent intent = run == null ? ChatIntent.OTHER : run.task().intent();
                Queue<AssistantMessage> queue = childOutputs.getOrDefault(intent, outputs);
                AssistantMessage output = Objects.requireNonNull(queue.poll(), "未设定专家响应：" + intent);
                return Flux.just(new ChatResponse(List.of(new Generation(output))));
            });
            StringRedisTemplate redis = mock(StringRedisTemplate.class);
            when(redis.opsForValue()).thenReturn(mock(ValueOperations.class));
            ToolRepPointerTool pointer = new ToolRepPointerTool(new ToolResponseMemory(redis, mock(ChatToolResponseMapper.class), properties, store.tasks),
                    properties, budget);
            OrderTool orders = new OrderTool();
            ReflectionTestUtils.setField(orders, "tasks", store.tasks);
            ReflectionTestUtils.setField(orders, "rideOrderService", rides);
            AmapRouteService route = mock(AmapRouteService.class);
            when(route.getDrivingRouteEst(anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenAnswer(invocation -> {
                EstRouteVO result = new EstRouteVO(); result.setEstKm("5"); result.setEstTime("600"); return result;
            });
            ReflectionTestUtils.setField(orders, "amapRouteService", route);
            ReflectionTestUtils.setField(orders, "orderRouteService", mock(OrderRouteService.class));
            AtomicLong ids = new AtomicLong(1000);
            when(rides.prepareOrderCreation(any())).thenAnswer(invocation -> {
                CreateOrderDTO dto = invocation.getArgument(0);
                return new PreparedOrderCreation(dto.getUserId(), dto.getCreationKey(), "test_hash", "owner", null, null);
            });
            when(rides.commitOrderCreation(any())).thenAnswer(invocation -> Long.toString(ids.incrementAndGet()));
            when(orderSearch.searchOrderById(anyString(), any())).thenReturn("司机正在前往上车点");
            when(weather.getWeatherByLatLon(anyDouble(), anyDouble(), any())).thenReturn("当前天气晴");
            when(rag.searchKnowledgeBase(anyString(), any())).thenReturn(ruleEvidence("允许按规则携带宠物"));
            OrderAgent order = new OrderAgent(experts, memory, context, store.tasks, json, orders, mock(POISearchTool.class),
                    pointer, mock(TrafficTool.class), mock(UserPOISearchTool.class), mock(GeoRegeoTool.class));
            DailyAgent daily = new DailyAgent(experts, memory, context, json, weather, mock(GeoRegeoTool.class),
                    mock(POISearchTool.class), userPOI, dailyTool, pointer, mock(POIAroundTool.class));
            SupportAgent support = new SupportAgent(experts, memory, context, json, orderSearch, tickets, pointer,
                    new TaskInfoTool(store.tasks, json), rag);
            ChatService service = new ChatServiceImpl(memory, context, order, new FallbackAgent(experts, memory, context),
                    daily, support, chats, mock(ClassificationCache.class), store.tasks, json, new TaskCoordinator(store.tasks, memory, json, mailboxProperties, childWorkers), classifier);
            ChatRateLimiter limiter = mock(ChatRateLimiter.class); when(limiter.tryAcquire(anyString())).thenReturn(true);
            mailboxProperties.setPollMillis(50);
            mailbox = new ChatMailbox(store, mailboxProperties, service, context, memory, limiter, schedule, workers);
            mailbox.start();
        }

        void route(String text, ChatIntent intent, TaskAction action, Supplier<String> target) {
            routes.put(text, () -> new TaskDecision(intent, action, target.get()));
        }
        void responses(AssistantMessage... messages) { outputs.addAll(List.of(messages)); }
        void responses(ChatIntent intent, AssistantMessage... messages) {
            childOutputs.computeIfAbsent(intent, ignored -> new ConcurrentLinkedQueue<>()).addAll(List.of(messages));
        }
        List<AgentEvent> send(String text, String request, String confirmation, String task, String hint) {
            mailbox.enqueue("1", "chat", new ChatParamDTO(text, request, confirmation, task, hint), ChatMailboxStore.Kind.CHAT);
            return mailbox.observe("1", request, 0).collectList().block(Duration.ofSeconds(10));
        }
        ChatTask task(ChatIntent intent) { return store.tasks.list("1", "chat", 32).stream().filter(task -> task.intent() == intent).findFirst().orElseThrow(); }
        ChatTask order() { return task(ChatIntent.ORDER); }
        List<Message> taskHistory(String id) {
            ChatTask task = store.tasks.get("1", "chat", id);
            TaskContext context = new TaskContext("1", "chat", "read", id, task.intent(), TaskAction.QUERY, task.referenceTaskId(),
                    null, task.historyRevision(), false);
            return store.tasks.page(context, 0, 256);
        }
        @Override public void close() { mailbox.close(); schedule.shutdownNow(); workers.shutdownNow(); childWorkers.shutdownNow(); }
    }
}
