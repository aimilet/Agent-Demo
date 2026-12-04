/** 订单任务工具边界测试：核对真实 schema、受限槽位及外部路线校验，禁止无效数值成为可确认报价。 */
package com.fancy.taxiagent.tasks;

import com.fancy.taxiagent.agentbase.amap.service.AmapRouteService;
import com.fancy.taxiagent.agentbase.execution.*;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.tool.OrderTool;
import com.fancy.taxiagent.domain.enums.OrderInfoEnum;
import com.fancy.taxiagent.domain.vo.EstRouteVO;
import com.fancy.taxiagent.service.RideOrderService;
import com.fancy.taxiagent.service.base.OrderRouteService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ChatTaskToolTest {
    /** schema 与手动分发使用同一 noRoute 字段；用户不能设置价格或用无效坐标污染任务。 */
    @Test
    void toolSchemaAndSlotValidationMatchTheActualDispatcher() throws Exception {
        Fixture f = new Fixture();
        var callback = Arrays.stream(ToolCallbacks.from(f.tool)).filter(tool ->
                tool.getToolDefinition().name().equals("getEstRouteAndPrice")).findFirst().orElseThrow();
        var properties = new ObjectMapper().readTree(callback.getToolDefinition().inputSchema()).path("properties");
        assertThat(properties.path("noRoute").path("type").textValue()).isEqualTo("boolean");
        assertThat(properties.has("requestedNoRoute")).isFalse();
        var input = new ObjectMapper().readTree(OrderTool.parameterCallback(f.tool).getToolDefinition().inputSchema())
                .path("properties").path("params").path("properties").path("slots");
        assertThat(input.path("additionalProperties").booleanValue()).isFalse();
        assertThat(input.path("properties").size()).isEqualTo(TaskRules.INPUT_FIELDS.size());
        TaskRules.INPUT_FIELDS.forEach(field -> assertThat(input.path("properties").path(field).path("type").textValue()).isEqualTo("string"));
        assertThat(input.path("properties").has("EST_PRICE")).isFalse();
        for (var bad : List.of(Map.of(OrderInfoEnum.EST_PRICE, "1"), Map.of(OrderInfoEnum.START_LAT, "91"),
                Map.of(OrderInfoEnum.START_LNG, "NaN"), Map.of(OrderInfoEnum.IS_EXPEDITED, "true"),
                Map.of(OrderInfoEnum.SCHEDULED_TIME, "2026-02-30 12:00:00"))) {
            assertThatThrownBy(() -> f.tool.saveNewOrderParam(new OrderTool.OrderParams(bad), f.context))
                    .isInstanceOf(MailboxException.class);
        }
        assertThat(f.database.tasks.get("1", "chat", f.task.taskId()).state()).isEmpty();
        assertThat(f.tool.markOrderReadyForCreate(f.context)).contains("尚未获得");
        verifyNoInteractions(f.rides);
    }

    /** 外部路线格式非法时立即停止，不以零距离替代，也不保存轨迹或发布确认标记。 */
    @Test
    void invalidRouteCannotPublishAnEstimateOrWriteExternalTrace() {
        Fixture f = new Fixture();
        f.tool.saveNewOrderParam(new OrderTool.OrderParams(Map.of(OrderInfoEnum.START_ADDRESS, "南门",
                OrderInfoEnum.START_LAT, "39.9", OrderInfoEnum.START_LNG, "116.4", OrderInfoEnum.END_ADDRESS, "北京南站",
                OrderInfoEnum.END_LAT, "39.865", OrderInfoEnum.END_LNG, "116.378", OrderInfoEnum.VEHICLE_TYPE, "1",
                OrderInfoEnum.IS_RESERVATION, "0", OrderInfoEnum.IS_EXPEDITED, "0")), f.context);
        f.tool.isNewOrderReady(f.context);
        EstRouteVO invalid = new EstRouteVO(); invalid.setEstKm("NaN"); invalid.setEstTime("600");
        when(f.route.getDrivingRouteEst(anyDouble(), anyDouble(), anyDouble(), anyDouble())).thenReturn(invalid);
        assertThatThrownBy(() -> f.tool.getEstRouteAndPrice(false, f.context)).isInstanceOf(MailboxException.class);
        assertThat(f.database.tasks.get("1", "chat", f.task.taskId()).state()).doesNotContainKeys("EST_PRICE", "ReadyforConfirm");
        verifyNoInteractions(f.traces);
        verifyNoInteractions(f.rides);
    }

    /** 工具持有服务器运行对象，模型无法通过 JSON 替换任务目标。 */
    private static final class Fixture {
        final ChatTaskTestDatabase database = new ChatTaskTestDatabase();
        final TaskContext task = database.tasks.bind("1", "chat", "request", ChatIntent.ORDER, TaskAction.NEW, null, null, null);
        final OrderTool tool = new OrderTool();
        final AmapRouteService route = mock(AmapRouteService.class);
        final OrderRouteService traces = mock(OrderRouteService.class);
        final RideOrderService rides = mock(RideOrderService.class);
        final ToolContext context;
        @SuppressWarnings("unchecked")
        Fixture() {
            AgentRun run = mock(AgentRun.class);
            when(run.task()).thenReturn(task);
            when(run.guarded(any(Supplier.class))).thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(0).get());
            context = new ToolContext(TaskToolContext.data(run, "1", "chat", null));
            ReflectionTestUtils.setField(tool, "tasks", database.tasks);
            ReflectionTestUtils.setField(tool, "amapRouteService", route);
            ReflectionTestUtils.setField(tool, "orderRouteService", traces);
            ReflectionTestUtils.setField(tool, "rideOrderService", rides);
        }
    }
}
