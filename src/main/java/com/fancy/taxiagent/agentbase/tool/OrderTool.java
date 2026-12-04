/** 订单工具：按任务读取与提交权威草稿，计算路线和价格，创建前检查实际报价授权。 */
package com.fancy.taxiagent.agentbase.tool;

import com.fancy.taxiagent.constant.ToolContextKeyConstants;
import com.fancy.taxiagent.agentbase.amap.service.AmapRouteService;
import com.fancy.taxiagent.agentbase.task.*;
import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.execution.MailboxException;
import com.fancy.taxiagent.domain.dto.CreateOrderDTO;
import com.fancy.taxiagent.domain.enums.OrderInfoEnum;
import com.fancy.taxiagent.domain.enums.RideVehicleType;
import com.fancy.taxiagent.domain.vo.EstRouteVO;
import com.fancy.taxiagent.domain.vo.PriceEstimateVO;
import com.fancy.taxiagent.service.RideOrderService;
import com.fancy.taxiagent.service.base.OrderRouteService;
import com.fancy.taxiagent.util.TimeUtil;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.util.ReflectionUtils;
import com.alibaba.fastjson2.JSON;
import java.util.LinkedHashMap;
import java.util.function.Function;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
@Slf4j
public class OrderTool {
    @Resource
    private ChatTaskStore tasks;
    @Resource
    private RideOrderService rideOrderService;
    @Resource
    private AmapRouteService amapRouteService;
    @Resource
    private OrderRouteService orderRouteService;

    /** 显式注册参数 schema：枚举 Map 的自动 schema 未声明键和值类型，不能直接交给模型。 */
    public static ToolCallback parameterCallback(OrderTool tool) {
        Map<String, Object> fields = new LinkedHashMap<>();
        TaskRules.INPUT_FIELDS.stream().sorted().forEach(field -> fields.put(field, Map.of("type", "string")));
        Map<String, Object> slots = Map.of("type", "object", "properties", fields, "additionalProperties", false,
                "description", "每次保存一至十项用户参数；地点使用 START_ADDRESS/END_ADDRESS，所有值包括坐标、车型及标记均为字符串。");
        Map<String, Object> params = Map.of("type", "object", "properties", Map.of("slots", slots),
                "required", List.of("slots"), "additionalProperties", false);
        String schema = JSON.toJSONString(Map.of("type", "object", "properties", Map.of("params", params),
                "required", List.of("params"), "additionalProperties", false));
        var method = ReflectionUtils.findMethod(OrderTool.class, "saveNewOrderParam", OrderParams.class, ToolContext.class);
        if (method == null) throw new IllegalStateException("订单参数工具与 schema 绑定不一致");
        return MethodToolCallback.builder().toolObject(tool).toolMethod(method)
                .toolDefinition(ToolDefinition.builder().name("saveNewOrderParam")
                        .description("保存新订单用户参数；使用 params.slots 和规定字段，全部值必须是 JSON 字符串。")
                        .inputSchema(schema).build()).build();
    }

    /** 保存经过校验的用户槽位；模型注册统一使用 parameterCallback 提供的固定字段定义。 */
    public String saveNewOrderParam(@ToolParam(description = "订单相关参数Map") OrderParams params,
            ToolContext toolContext) {
        return withState(toolContext, state -> {
            log.info("[OrderTool]: 保存订单任务参数");
            ToolNotifySupport.notifyToolListener(toolContext, "保存新订单相关参数 (saveNewOrderParam)");
            if (params == null || params.slots() == null || params.slots().isEmpty() || params.slots().size() > 10)
                throw new MailboxException("订单参数不能为空或超过字段上限。");
            params.slots().forEach(TaskRules::inputField);
            // 遍历经过验证的用户槽位。
            for (OrderInfoEnum key : params.slots.keySet()) {
                statePut(state, key.name(), params.slots.get(key));
            }
            String allParams = params.slots.keySet().stream()
                    .map(Enum::name)
                    .collect(Collectors.joining(";"));
            return "已保存以下参数：" + allParams;
        });
    }

    @Tool(description = "获取新订单参数是否已准备好")
    public String isNewOrderReady(ToolContext toolContext) {
        return withState(toolContext, state -> {
            log.info("[OrderTool]: isNewOrderReady()");
            ToolNotifySupport.notifyToolListener(toolContext, "获取新订单参数是否已准备好 (isNewOrderReady)");
            List<OrderInfoEnum> lackList = new ArrayList<>();
            List<OrderInfoEnum> errorList = new ArrayList<>();

            for (OrderInfoEnum key : OrderInfoEnum.values()) {
                if(key.equals(OrderInfoEnum.EST_PRICE) || key.equals(OrderInfoEnum.MONGO_TRACE_ID) || key.equals(OrderInfoEnum.EST_DISTANCE_KM)){
                    continue;
                }
                Object o = stateGetObj(state, key.name());
                if (o == null) {
                    if (key.equals(OrderInfoEnum.SCHEDULED_TIME)) {
                        // 如果有预约字段且为1则判定缺少，如果没有则不加入
                        Object isRev = stateGetObj(state, OrderInfoEnum.IS_RESERVATION.name());
                        if (isRev != null && isRev.toString().equals("1")) {
                            lackList.add(key);
                            continue;
                        }
                        continue;
                    }
                    lackList.add(key);
                    continue;
                }
                String value = o.toString();
                try { TaskRules.inputField(key, value); }
                catch (MailboxException invalid) {
                    log.warn("订单槽位校验失败: field={}", key.name());
                    errorList.add(key);
                    stateDel(state, key.name());
                }
            }
            // 如果没有准备好，返回“缺哪些枚举Name”，都准备好则返回“已准备好进行路径规划”并写入参数
            if (lackList.isEmpty() && errorList.isEmpty()) {
                statePut(state, "ReadyforRoute", "true");
                return "参数已准备好，使用getEstRouteAndPrice()进行算价和/或路径规划。";
            }
            List<String> parts = new ArrayList<>();
            if (!lackList.isEmpty()) {
                String lackStr = lackList.stream().map(Enum::name).collect(Collectors.joining(";"));
                parts.add("缺少的参数：" + lackStr);
            }
            if (!errorList.isEmpty()) {
                String errorStr = errorList.stream().map(Enum::name).collect(Collectors.joining(";"));
                parts.add("由于格式错误被删除的参数：" + errorStr);
            }
            return String.join("；", parts);
        });
    }

    @Tool(description = "对准备好的新订单进行路径规划并计算预期价格")
    public String getEstRouteAndPrice(@ToolParam(description = "不进行路径规划") boolean noRoute, ToolContext toolContext) {
        return withState(toolContext, state -> {
            boolean reuseRoute = noRoute;
            log.info("[OrderTool]: getEstRouteAndPrice(), 不进行路径规划: {}", reuseRoute);
            ToolNotifySupport.notifyToolListener(toolContext, "对准备好的新订单进行路径规划并计算预期价格 (getEstRouteAndPrice)");

            if (!"true".equals(stateGetObj(state, "ReadyforRoute"))) {
                return "请使用isNewOrderReady()先检查订单参数是否完备";
            }
            // 旧路径仅供清理；缺少有效距离或耗时时必须重新规划，不能沿用修改前的报价。
            reuseRoute = reuseRoute && state.fields.containsKey(OrderInfoEnum.MONGO_TRACE_ID.name())
                    && state.fields.containsKey(OrderInfoEnum.EST_DISTANCE_KM.name()) && state.fields.containsKey("EST_TIME");
            // 重新规划前清理本任务原有路径。
            if(stateGetObj(state,OrderInfoEnum.MONGO_TRACE_ID.name()) != null && !reuseRoute){
                orderRouteService.deleteByTraceId(stateGet(state, OrderInfoEnum.MONGO_TRACE_ID.name()));
                stateDel(state, OrderInfoEnum.MONGO_TRACE_ID.name());
            }
            String startLat = stateGet(state, OrderInfoEnum.START_LAT.name());
            String startLng = stateGet(state, OrderInfoEnum.START_LNG.name());
            String endLat = stateGet(state, OrderInfoEnum.END_LAT.name());
            String endLng = stateGet(state, OrderInfoEnum.END_LNG.name());

            // 调用后生成一个UUID作为mongoid，路径规划后估价并存mongo
            if (reuseRoute){
                PriceEstimateVO estPrice = getEstPrice(stateGet(state, OrderInfoEnum.EST_DISTANCE_KM.name()),
                        stateGet(state, "EST_TIME"),
                        stateGet(state, OrderInfoEnum.IS_RESERVATION.name()),
                        stateGet(state, OrderInfoEnum.IS_EXPEDITED.name()),
                        stateGet(state, OrderInfoEnum.VEHICLE_TYPE.name()));
                putPricePara(state, estPrice);
                statePut(state, OrderInfoEnum.EST_PRICE.name(), estPrice.getEstPrice().toPlainString());
                stateDel(state, "ReadyforRoute");
                statePut(state, "ReadyforConfirm", "true");
                return String.format("新订单完成算价，预计里程%sKm，预计耗时%s分钟，预计价格%s元。请使用notifyUser()通知用户确认。",
                        stateGet(state, OrderInfoEnum.EST_DISTANCE_KM.name()),
                        TimeUtil.getMinutes(stateGet(state, "EST_TIME")), estPrice.getEstPrice());
            }
            String mongoId = UUID.randomUUID().toString();
            EstRouteVO estRoute = amapRouteService.getDrivingRouteEst(Double.parseDouble(startLng),
                    Double.parseDouble(startLat), Double.parseDouble(endLng), Double.parseDouble(endLat));
            PriceEstimateVO estPrice = getEstPrice(estRoute.getEstKm(), estRoute.getEstTime(),
                    stateGet(state, OrderInfoEnum.IS_RESERVATION.name()),
                    stateGet(state, OrderInfoEnum.IS_EXPEDITED.name()),
                    stateGet(state, OrderInfoEnum.VEHICLE_TYPE.name()));
            // 路线数值通过校验后才保存外部轨迹，非法结果不能产生半份报价。
            orderRouteService.addOrder(mongoId, estRoute);
            putPricePara(state, estPrice);
            statePut(state, OrderInfoEnum.MONGO_TRACE_ID.name(), mongoId);
            statePut(state, OrderInfoEnum.EST_PRICE.name(), estPrice.getEstPrice().toPlainString());
            statePut(state, OrderInfoEnum.EST_DISTANCE_KM.name(), estRoute.getEstKm());
            statePut(state, "EST_TIME", estRoute.getEstTime());
            // 算价事实随本次工具结果提交到任务，供后续发布确认版本。
            stateDel(state, "ReadyforRoute");
            statePut(state, "ReadyforConfirm", "true");

            return String.format("新订单完成路径规划和算价，预计里程%sKm，预计全程耗时%s分钟，预计价格%s元。请使用notifyUser()通知用户确认。", estRoute.getEstKm(),
                    TimeUtil.getMinutes(estRoute.getEstTime()), estPrice.getEstPrice());
        });
    }

    @Tool(description = "解释当前订单价格构成")
    public String explainPrice(ToolContext toolContext) {
        return withState(toolContext, state -> {
            log.info("[OrderTool]: explainPrice()");
            ToolNotifySupport.notifyToolListener(toolContext, "解释当前订单价格构成 (explainPrice)");

            if (!"true".equals(stateGetObj(state, "ReadyforConfirm"))) {
                return "请使用getEstRouteAndPrice()先进行算价和/或路径规划。";
            }
            // 获取里程费、时长费、远途费、加急费、倍率，解释如何计算。
            String estDistanceKmStr = stateGet(state, OrderInfoEnum.EST_DISTANCE_KM.name());
            String estTimeSecStr = stateGet(state, "EST_TIME");
            String vehicleTypeStr = stateGet(state, OrderInfoEnum.VEHICLE_TYPE.name());
            String isExpeditedStr = stateGet(state, OrderInfoEnum.IS_EXPEDITED.name());
            String isReservationStr = stateGet(state, OrderInfoEnum.IS_RESERVATION.name());

            // 价格说明使用任务中的业务数值，缺少拆分时根据同一份路线重新计算。
            boolean lackBreakdown = stateGetObj(state, PriceEnum.PRICE_RADIO.name()) == null
                    || stateGetObj(state, PriceEnum.MILEAGE_FEE.name()) == null
                    || stateGetObj(state, PriceEnum.LONG_DISTANCE_SURCHARGE.name()) == null
                    || stateGetObj(state, PriceEnum.TIME_FEE.name()) == null
                    || stateGetObj(state, PriceEnum.EXPEDITED_FEE.name()) == null
                    || stateGetObj(state, OrderInfoEnum.EST_PRICE.name()) == null;
            if (lackBreakdown) {
                PriceEstimateVO rebuilt = getEstPrice(estDistanceKmStr, estTimeSecStr, isReservationStr, isExpeditedStr, vehicleTypeStr);
                putPricePara(state, rebuilt);
                statePut(state, OrderInfoEnum.EST_PRICE.name(), rebuilt.getEstPrice().toPlainString());
            }

            BigDecimal distanceKm = nonnegative(estDistanceKmStr);
            BigDecimal durationSec = nonnegative(estTimeSecStr);
            BigDecimal minutes = durationSec.divide(new BigDecimal("60"), 0, RoundingMode.CEILING);

            BigDecimal priceRadio = new BigDecimal(stateGet(state, PriceEnum.PRICE_RADIO.name()));
            BigDecimal mileageFee = new BigDecimal(stateGet(state, PriceEnum.MILEAGE_FEE.name()));
            BigDecimal longDistanceFee = new BigDecimal(stateGet(state, PriceEnum.LONG_DISTANCE_SURCHARGE.name()));
            BigDecimal timeFee = new BigDecimal(stateGet(state, PriceEnum.TIME_FEE.name()));
            BigDecimal expeditedFee = new BigDecimal(stateGet(state, PriceEnum.EXPEDITED_FEE.name()));
            BigDecimal estPrice = new BigDecimal(stateGet(state, OrderInfoEnum.EST_PRICE.name()));

            BigDecimal startPrice = new BigDecimal("8.00");
            BigDecimal startDistanceKm = new BigDecimal("2.0");
            BigDecimal perKmFee = new BigDecimal("2.20");
            BigDecimal perMinFee = new BigDecimal("0.50");
            BigDecimal longDistanceThresholdKm = new BigDecimal("20.0");
            BigDecimal longDistanceSurchargePerKm = perKmFee.multiply(new BigDecimal("0.50"));

            BigDecimal overStartKm = distanceKm.subtract(startDistanceKm);
            if (overStartKm.signum() < 0) {
                overStartKm = BigDecimal.ZERO;
            }
            BigDecimal longOverKm = distanceKm.subtract(longDistanceThresholdKm);
            if (longOverKm.signum() < 0) {
                longOverKm = BigDecimal.ZERO;
            }

            BigDecimal subTotal = mileageFee.add(timeFee).add(longDistanceFee);
            BigDecimal preMultiply = subTotal.add(expeditedFee);

            int vehicleTypeCode = Integer.parseInt(vehicleTypeStr);
            String vehicleTypeName = RideVehicleType.fromCode(vehicleTypeCode).getDesc();
            boolean expedited = "1".equals(isExpeditedStr);

            StringBuilder sb = new StringBuilder();
            sb.append("当前订单预估费用说明（金额保留2位小数，四舍五入）\n");
            sb.append(String.format("- 预计里程：%s km；预计用时：%s 分钟（按秒换算并向上取整）\n",
                    distanceKm.stripTrailingZeros().toPlainString(), minutes.toPlainString()));
            sb.append(String.format("- 车型：%s；是否加急：%s\n", vehicleTypeName, expedited ? "是" : "否"));
            sb.append("\n费用构成（先加总，再乘倍率）：\n");
            sb.append(String.format("1) 基础里程费 = 起步价%s元（含%skm） + 超里程费 max(0, D-%skm)×%s元/km\n",
                    startPrice.toPlainString(), startDistanceKm.stripTrailingZeros().toPlainString(),
                    startDistanceKm.stripTrailingZeros().toPlainString(), perKmFee.toPlainString()));
            sb.append(String.format("   - 本单超里程：%s km；基础里程费：%s 元\n",
                    overStartKm.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString(),
                    mileageFee.setScale(2, RoundingMode.HALF_UP).toPlainString()));
            sb.append(String.format("2) 时长费 = ceil(T秒/60)×%s元/分钟\n", perMinFee.toPlainString()));
            sb.append(String.format("   - 本单计费分钟：%s 分钟；时长费：%s 元\n",
                    minutes.toPlainString(), timeFee.setScale(2, RoundingMode.HALF_UP).toPlainString()));
            sb.append(String.format("3) 远途/空驶费 = max(0, D-%skm)×(%s元/km×50%%)\n",
                    longDistanceThresholdKm.stripTrailingZeros().toPlainString(), perKmFee.toPlainString()));
            sb.append(String.format("   - 本单远途里程：%s km；远途/空驶费：%s 元\n",
                    longOverKm.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString(),
                    longDistanceFee.setScale(2, RoundingMode.HALF_UP).toPlainString()));
            sb.append(String.format("4) 加急费：%s 元（加急固定调度费，未加急则为0）\n",
                    expeditedFee.setScale(2, RoundingMode.HALF_UP).toPlainString()));
            sb.append(String.format("\n小计 = 基础里程费(%s) + 时长费(%s) + 远途/空驶费(%s) = %s 元\n",
                    mileageFee.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    timeFee.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    longDistanceFee.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    subTotal.setScale(2, RoundingMode.HALF_UP).toPlainString()));
            sb.append(String.format("加急后小计 = 小计(%s) + 固定加急费(%s) = %s 元\n",
                    subTotal.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    expeditedFee.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    preMultiply.setScale(2, RoundingMode.HALF_UP).toPlainString()));
            sb.append(String.format("5) 乘算倍率：%s（车型倍率 + 加急动态倍率）\n", priceRadio.setScale(2, RoundingMode.HALF_UP).toPlainString()));
            sb.append(String.format("\n最终预估一口价 = 加急后小计(%s) × 倍率(%s) = %s 元\n",
                    preMultiply.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    priceRadio.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    estPrice.setScale(2, RoundingMode.HALF_UP).toPlainString()));

            // 省钱建议：根据是否加急 / 车型（2、3）给出建议；如果没有更便宜的明确指出
            sb.append("\n如果您觉得价格偏高，可以考虑：\n");
            boolean hasSuggestion = false;

            if (expedited) {
                PriceEstimateVO noExped = getEstPrice(estDistanceKmStr, estTimeSecStr, isReservationStr, "0", vehicleTypeStr);
                BigDecimal save = estPrice.subtract(noExped.getEstPrice());
                if (save.signum() > 0) {
                    sb.append(String.format("- 关闭加急：预计可省 %s 元（从 %s 元降至 %s 元）\n",
                            save.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                            estPrice.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                            noExped.getEstPrice().setScale(2, RoundingMode.HALF_UP).toPlainString()));
                    hasSuggestion = true;
                }
            }

            if (vehicleTypeCode == 2 || vehicleTypeCode == 3) {
                // 优先建议降到快车（1），并给出可省金额
                PriceEstimateVO cheaper = getEstPrice(estDistanceKmStr, estTimeSecStr, isReservationStr, isExpeditedStr, "1");
                BigDecimal save = estPrice.subtract(cheaper.getEstPrice());
                if (save.signum() > 0) {
                    sb.append(String.format("- 选择快车(车型1)：预计可省 %s 元（从 %s 元降至 %s 元）\n",
                            save.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                            estPrice.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                            cheaper.getEstPrice().setScale(2, RoundingMode.HALF_UP).toPlainString()));
                    hasSuggestion = true;
                }
                if (vehicleTypeCode == 3) {
                    PriceEstimateVO downTo2 = getEstPrice(estDistanceKmStr, estTimeSecStr, isReservationStr, isExpeditedStr, "2");
                    BigDecimal save2 = estPrice.subtract(downTo2.getEstPrice());
                    if (save2.signum() > 0) {
                        String type3Name = RideVehicleType.fromCode(3).getDesc();
                        String type2Name = RideVehicleType.fromCode(2).getDesc();
                        sb.append(String.format("- 从%s(车型3)降到%s(车型2)：预计可省 %s 元（从 %s 元降至 %s 元）\n",
                                type3Name,
                                type2Name,
                                save2.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                                estPrice.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                                downTo2.getEstPrice().setScale(2, RoundingMode.HALF_UP).toPlainString()));
                        hasSuggestion = true;
                    }
                }
            }

            if (!hasSuggestion) {
                sb.append("- 当前已是最省组合（快车且未加急）。若想进一步降低费用，只能通过减少行程距离/时长（如更换上下车点、避开拥堵时段）\n");
            }

            sb.append("\n提示：以上为预估价格，实际费用可能受实时路况/路线变化等因素影响。\n");
            return sb.toString();
        });
    }

    @Tool(description = "通知用户检查新订单参数并确认创建订单")
    public String notifyUser(ToolContext toolContext) {
        return withState(toolContext, state -> "true".equals(stateGetObj(state, "ReadyforConfirm"))
                ? "" : "尚未形成当前订单的有效报价，请先检查参数并重新算价。");
    }

    @Tool(description = "用户确认参数无误后，标记订单为可创建态")
    public String markOrderReadyForCreate(ToolContext toolContext) {
        return withState(toolContext, state -> {
            log.info("[OrderTool]: markOrderReadyForCreate()");
            ToolNotifySupport.notifyToolListener(toolContext, "用户确认参数无误后，标记订单为可创建态 (markOrderReadyForCreate)");

            if (!java.util.Objects.equals(state.snapshot.approvedRevision(), state.snapshot.draftRevision()))
                return "尚未获得当前报价的明确用户确认，请使用notifyUser()等待确认。";
            statePut(state, "ReadyForCreate", "true");
            return "订单可创建，使用createOrder()创建";
        });
    }

    @Tool(description = "创建订单")
    public String createOrder(ToolContext toolContext) {
        return withState(toolContext, state -> {
            log.info("[OrderTool]: createOrder()");
            ToolNotifySupport.notifyToolListener(toolContext, "创建订单 (createOrder)");

            if (!java.util.Objects.equals(state.snapshot.approvedRevision(), state.snapshot.draftRevision()))
                return "尚未获得当前报价的有效创建授权。";
            if (!"true".equals(stateGetObj(state, "ReadyForCreate"))) {
                return "订单非可创建态";
            }
            CreateOrderDTO orderDTO = CreateOrderDTO.builder()
                    .userId(toolContext.getContext().get(ToolContextKeyConstants.USER_ID).toString())
                    .creationKey("task_" + state.snapshot.taskId())
                    .mongoTraceId(stateGet(state, OrderInfoEnum.MONGO_TRACE_ID.name()))
                    .vehicleType(Integer.parseInt(stateGet(state, OrderInfoEnum.VEHICLE_TYPE.name())))
                    .isReservation(Integer.parseInt(stateGet(state, OrderInfoEnum.IS_RESERVATION.name())))
                    .isExpedited(Integer.parseInt(stateGet(state, OrderInfoEnum.IS_EXPEDITED.name())))
                    .scheduledTime(stateGetObj(state, OrderInfoEnum.SCHEDULED_TIME.name()) == null ? null :
                            TimeUtil.parse(stateGet(state, OrderInfoEnum.SCHEDULED_TIME.name())))
                    .startAddress(stateGet(state, OrderInfoEnum.START_ADDRESS.name()))
                    .startLat(new BigDecimal(stateGet(state, OrderInfoEnum.START_LAT.name())))
                    .startLng(new BigDecimal(stateGet(state, OrderInfoEnum.START_LNG.name())))
                    .endAddress(stateGet(state, OrderInfoEnum.END_ADDRESS.name()))
                    .endLat(new BigDecimal(stateGet(state, OrderInfoEnum.END_LAT.name())))
                    .endLng(new BigDecimal(stateGet(state, OrderInfoEnum.END_LNG.name())))
                    .estPrice(new BigDecimal(stateGet(state, OrderInfoEnum.EST_PRICE.name())))
                    .estDistance(new BigDecimal(stateGet(state, OrderInfoEnum.EST_DISTANCE_KM.name())))
                    .radio(new BigDecimal(stateGet(state, PriceEnum.PRICE_RADIO.name())))
                    .build();
            var prepared = rideOrderService.prepareOrderCreation(orderDTO);
            AgentRun run = TaskToolContext.run(toolContext);
            TaskContext task = TaskToolContext.task(toolContext);
            String orderId = run.guarded(() -> {
                String created = rideOrderService.commitOrderCreation(prepared);
                if (created == null || !created.matches("[1-9][0-9]{0,18}")) throw new MailboxException("没有得到有效的订单创建结果。");
                tasks.commitOrder(task, state.snapshot, state.fields, created);
                return created;
            });
            state.committed = true;
            String estDistanceKm = stateGet(state, OrderInfoEnum.EST_DISTANCE_KM.name());
            String estTimeSec = stateGet(state, "EST_TIME");
            String estPriceStr = stateGet(state, OrderInfoEnum.EST_PRICE.name());

            state.createdOrderId = orderId;
            return String.format("订单已创建，订单编号%s，预计里程%sKm，预计全程耗时%s分钟，预计价格%s元。当前下单任务已完成，同一会话可以继续查询订单或其他问题。",
                    orderId,
                    estDistanceKm,
                    TimeUtil.getMinutes(estTimeSec),
                    estPriceStr);
        });
    }


    public record OrderParams(
            // 字段由枚举限定，值保持字符串并由 TaskRules 校验。
            Map<OrderInfoEnum, String> slots) {
    }

    public enum PriceEnum{
        PRICE_RADIO("乘算倍率"),
        MILEAGE_FEE("里程费"),
        LONG_DISTANCE_SURCHARGE("远途/空驶费"),
        TIME_FEE("时长费"),
        EXPEDITED_FEE("加急费");

        private final String description;
        PriceEnum(String description) {
            this.description = description;
        }
    }

    /** 将业务计算的价格拆分写入同一个任务状态副本。 */
    private void putPricePara(OrderState state, PriceEstimateVO vo){
        statePut(state, PriceEnum.PRICE_RADIO.name(), vo.getEstPriceRadio().toPlainString());
        statePut(state, PriceEnum.MILEAGE_FEE.name(), vo.getEstPriceBase().toPlainString());
        statePut(state, PriceEnum.LONG_DISTANCE_SURCHARGE.name(), vo.getEstPriceDistance().toPlainString());
        statePut(state, PriceEnum.TIME_FEE.name(), vo.getEstPriceTime().toPlainString());
        statePut(state, PriceEnum.EXPEDITED_FEE.name(), vo.getEstPriceExpedited().toPlainString());
    }

    /** 工具计算在事务外进行，成功后一次性提交状态；已结束任务不再次执行写操作。 */
    private String withState(ToolContext context, Function<OrderState, String> work) {
        AgentRun run = TaskToolContext.run(context);
        run.checkActive();
        TaskContext task = TaskToolContext.task(context);
        if (!task.order()) throw new MailboxException("当前任务不能修改订单草稿。");
        ChatTask snapshot = tasks.get(task.userId(), task.chatId(), task.taskId());
        if (snapshot.status() == ChatTask.Status.COMPLETED)
            return "该任务已经创建订单 " + snapshot.orderId() + "，请查询已有订单或开始新下单任务。";
        if (snapshot.status() == ChatTask.Status.CANCELLED) return "该下单草稿已经取消。";
        OrderState state = new OrderState(snapshot);
        String result = work.apply(state);
        if (!state.committed && (!snapshot.state().equals(state.fields) || state.createdOrderId != null))
            run.guarded(() -> tasks.commitOrder(task, snapshot, state.fields, state.createdOrderId));
        return result;
    }

    /** 单个工具使用自己的可变字段副本，其他任务及缓存不会看到半份计算结果。 */
    private static final class OrderState {
        final ChatTask snapshot;
        final Map<String, String> fields;
        String createdOrderId;
        boolean committed;
        OrderState(ChatTask snapshot) { this.snapshot = snapshot; this.fields = new LinkedHashMap<>(snapshot.state()); }
    }

    private void statePut(OrderState state, String key, String value) { state.fields.put(key, value); }
    private Object stateGetObj(OrderState state, String key) { return state.fields.get(key); }
    private String stateGet(OrderState state, String key) {
        String value = state.fields.get(key);
        if (value == null) throw new MailboxException("缺少必要订单参数，请先补齐草稿。");
        return value;
    }
    private void stateDel(OrderState state, String key) { state.fields.remove(key); }

    /** 外部路线数值无效时立即停止计算，禁止用零距离生成可确认报价。 */
    private BigDecimal nonnegative(String text) {
        if (text == null || !text.matches("[0-9]{1,18}(\\.[0-9]{1,12})?"))
            throw new MailboxException("路线距离或耗时格式无效，请重新规划。");
        return new BigDecimal(text);
    }

    /** 复用既有价格规则，不在模型文本中推导实际创建金额。 */
    private PriceEstimateVO getEstPrice(String estKm, String estTime, String isRev, String isExped,
            String vehicleType) {
        // estTime是秒单位注意换算，estKm是公里单位，可能包含小数点。
        BigDecimal distanceKm = nonnegative(estKm);
        BigDecimal durationSec = nonnegative(estTime);
        boolean expedited = "1".equals(isExped);
        int vehicleTypeCode = Integer.parseInt(vehicleType);

        // 计价规则：金额 2 位小数 HALF_UP
        final int MONEY_SCALE = 2;

        // 1) 计算基础里程费（起步价 + 里程费）
        // - 起步价 8.00，含 2.0km
        // - 里程费 2.20/km（仅超出 2km 的部分，且这里用“基准单价”计算全部超里程）
        BigDecimal startPrice = new BigDecimal("8.00");
        BigDecimal startDistanceKm = new BigDecimal("2.0");
        BigDecimal perKmFee = new BigDecimal("2.20");

        BigDecimal overStartKm = distanceKm.subtract(startDistanceKm);
        if (overStartKm.signum() < 0) {
            overStartKm = BigDecimal.ZERO;
        }
        BigDecimal mileageFee = overStartKm.multiply(perKmFee);
        BigDecimal priceBase = startPrice.add(mileageFee);

        // 2) 计算远途/空驶费：超出 20km 的部分，加收“里程费的 50%”
        BigDecimal longDistanceThresholdKm = new BigDecimal("20.0");
        BigDecimal longOverKm = distanceKm.subtract(longDistanceThresholdKm);
        if (longOverKm.signum() < 0) {
            longOverKm = BigDecimal.ZERO;
        }
        BigDecimal longDistanceSurchargePerKm = perKmFee.multiply(new BigDecimal("0.50"));
        BigDecimal priceDistance = longOverKm.multiply(longDistanceSurchargePerKm);

        // 3) 计算时长费：0.50/min。
        // 约定：秒 -> 分钟，向上取整到整数分钟（与常见计费习惯一致，且避免低估）。
        BigDecimal minutes = durationSec.divide(new BigDecimal("60"), 0, RoundingMode.CEILING);
        BigDecimal perMinFee = new BigDecimal("0.50");
        BigDecimal priceTime = minutes.multiply(perMinFee);

        // 4) 加急：固定调度费 5.00 + 动态倍率 +0.2
        BigDecimal priceExpedited = expedited ? new BigDecimal("5.00") : BigDecimal.ZERO;

        // 5) 车型倍率：按文档：1->1.0, 2->1.6, 3->2.5
        BigDecimal vehicleMultiplier = switch (vehicleTypeCode) {
            case 2 -> new BigDecimal("1.60");
            case 3 -> new BigDecimal("2.50");
            default -> BigDecimal.ONE;
        };
        BigDecimal expediteMultiplier = expedited ? new BigDecimal("0.20") : BigDecimal.ZERO;
        BigDecimal finalMultiplier = vehicleMultiplier.add(expediteMultiplier);

        // 6) 最终价：(小计价格 + 固定加急费) * (车型倍率 + 加急动态倍率)
        BigDecimal subTotal = priceBase.add(priceTime).add(priceDistance);
        BigDecimal estPrice = subTotal.add(priceExpedited).multiply(finalMultiplier);

        return PriceEstimateVO.builder()
                .estPrice(estPrice.setScale(MONEY_SCALE, RoundingMode.HALF_UP))
                .estPriceRadio(finalMultiplier.setScale(MONEY_SCALE, RoundingMode.HALF_UP))
                .estPriceBase(priceBase.setScale(MONEY_SCALE, RoundingMode.HALF_UP))
                .estPriceTime(priceTime.setScale(MONEY_SCALE, RoundingMode.HALF_UP))
                .estPriceDistance(priceDistance.setScale(MONEY_SCALE, RoundingMode.HALF_UP))
                .estPriceExpedited(priceExpedited.setScale(MONEY_SCALE, RoundingMode.HALF_UP))
                .build();
    }
}



