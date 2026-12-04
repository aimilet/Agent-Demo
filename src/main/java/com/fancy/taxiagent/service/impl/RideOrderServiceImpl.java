/** 订单生命周期服务：创建幂等，状态、司机占用和超时待办共用短事务，认证身份由服务端传入。 */
package com.fancy.taxiagent.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fancy.taxiagent.agentbase.amap.service.AmapGeoRegeoService;
import com.fancy.taxiagent.agentbase.amap.service.AmapRouteService;
import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.domain.dto.CreateOrderDTO;
import com.fancy.taxiagent.domain.dto.PreparedOrderCreation;
import com.fancy.taxiagent.service.base.OrderCreationStore;
import com.fancy.taxiagent.service.base.DriverOrderStore;
import com.fancy.taxiagent.service.base.OrderCreationInput;
import com.fancy.taxiagent.service.base.OrderIdAllocator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fancy.taxiagent.domain.entity.OrderRoute;
import com.fancy.taxiagent.security.UserTokenContext;
import com.fancy.taxiagent.service.base.DriverGeoIndex;
import com.fancy.taxiagent.service.base.OrderDelayQueue;
import com.fancy.taxiagent.service.base.OrderGeoPool;
import com.fancy.taxiagent.service.base.OrderGrabService;
import com.fancy.taxiagent.service.base.OrderRouteService;
import com.fancy.taxiagent.domain.dto.Point;
import com.fancy.taxiagent.domain.vo.RideOrderVO;
import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.domain.enums.RideOrderStatus;
import com.fancy.taxiagent.domain.enums.RideVehicleType;
import com.fancy.taxiagent.domain.enums.UserRole;
import com.fancy.taxiagent.domain.response.PageResult;
import com.fancy.taxiagent.domain.vo.OrderBillVO;
import com.fancy.taxiagent.domain.vo.PriceEstimateVO;
import com.fancy.taxiagent.exception.BusinessException;
import com.fancy.taxiagent.mapper.RideOrderMapper;
import com.fancy.taxiagent.service.RideOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
@Slf4j
public class RideOrderServiceImpl implements RideOrderService {

    private final RideOrderMapper rideOrderMapper;
    private final AmapRouteService amapRouteService;
    private final OrderRouteService orderRouteService;
    private final AmapGeoRegeoService amapGeoRegeoService;
    private final OrderGrabService orderGrabService;
    private final OrderDelayQueue orderDelayQueue;
    private final OrderGeoPool orderGeoPool;
    private final DriverGeoIndex driverGeoIndex;
    private final RideOrderTimeoutProperties timeoutProperties;
    private final RedissonClient redissonClient;
    private final OrderCreationStore creationStore;
    private final OrderIdAllocator orderIds;
    private final ObjectMapper objectMapper;
    private final DriverOrderStore driverOrders;

    /**
     * 获取订单状态机锁的最长等待时长（秒）
     * <p>
     * 状态流转是毫秒级操作，等待时间只需覆盖"恰好有另一个请求正在处理同一订单"。
     * 取小值是为了让排队失败的请求尽快拿到明确回复，而不是长时间挂起。
     */
    private static final long ORDER_LOCK_WAIT_SECONDS = 3L;

    @Override
    public PriceEstimateVO estimatePrice(Point startPoint, Point endPoint, Integer vehicleType, Integer isExpedited) {
        if (startPoint == null || endPoint == null) {
            throw new IllegalArgumentException("起终点经纬度不能为空");
        }
        if (startPoint.getLat() == null || startPoint.getLng() == null
                || endPoint.getLat() == null || endPoint.getLng() == null) {
            throw new IllegalArgumentException("起终点经纬度不能为空");
        }

        // 调用高德路径规划获取估算里程和时间
        var estRoute = amapRouteService.getDrivingRouteEst(
                startPoint.getLng().doubleValue(),
                startPoint.getLat().doubleValue(),
                endPoint.getLng().doubleValue(),
                endPoint.getLat().doubleValue()
        );

        return calculatePrice(estRoute.getEstKm(), estRoute.getEstTime(), vehicleType, isExpedited);
    }

    private PriceEstimateVO calculatePrice(String estKm, String estTime, Integer vehicleType, Integer isExpedited) {
        // 计价规则：金额 2 位小数 HALF_UP
        final int MONEY_SCALE = 2;

        BigDecimal distanceKm;
        try {
            distanceKm = estKm == null ? BigDecimal.ZERO : new BigDecimal(estKm.trim());
        } catch (Exception ignored) {
            distanceKm = BigDecimal.ZERO;
        }
        if (distanceKm.signum() < 0) {
            distanceKm = BigDecimal.ZERO;
        }

        BigDecimal durationSec;
        try {
            durationSec = estTime == null ? BigDecimal.ZERO : new BigDecimal(estTime.trim());
        } catch (Exception ignored) {
            durationSec = BigDecimal.ZERO;
        }
        if (durationSec.signum() < 0) {
            durationSec = BigDecimal.ZERO;
        }

        boolean expedited = isExpedited != null && isExpedited == 1;

        int vehicleTypeCode = vehicleType == null ? 1 : vehicleType;

        // 1) 计算基础里程费（起步价 + 里程费）
        // - 起步价 8.00，含 2.0km
        // - 里程费 2.20/km（仅超出 2km 的部分）
        BigDecimal startPrice = new BigDecimal("8.00");
        BigDecimal startDistanceKm = new BigDecimal("2.0");
        BigDecimal perKmFee = new BigDecimal("2.20");

        BigDecimal overStartKm = distanceKm.subtract(startDistanceKm);
        if (overStartKm.signum() < 0) {
            overStartKm = BigDecimal.ZERO;
        }
        BigDecimal mileageFee = overStartKm.multiply(perKmFee);
        BigDecimal priceBase = startPrice.add(mileageFee);

        // 2) 计算远途/空驶费：超出 20km 的部分，加收"里程费的 50%"
        BigDecimal longDistanceThresholdKm = new BigDecimal("20.0");
        BigDecimal longOverKm = distanceKm.subtract(longDistanceThresholdKm);
        if (longOverKm.signum() < 0) {
            longOverKm = BigDecimal.ZERO;
        }
        BigDecimal longDistanceSurchargePerKm = perKmFee.multiply(new BigDecimal("0.50"));
        BigDecimal priceDistance = longOverKm.multiply(longDistanceSurchargePerKm);

        // 3) 计算时长费：0.50/min。秒 -> 分钟，向上取整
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

    /** 单次 HTTP 下单使用同一准备/提交路径，提交后发布不影响已提交订单的身份。 */
    @Override public String createOrder(CreateOrderDTO dto) {
        return commitOrderCreation(prepareOrderCreation(dto));
    }

    /** 先校验和领取幂等身份，已完成请求不再重复调用外部服务。 */
    @Override public PreparedOrderCreation prepareOrderCreation(CreateOrderDTO dto) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("外部下单准备必须在业务提交事务之外执行");
        if (dto == null) throw new IllegalArgumentException("订单创建参数不能为空");
        if (dto.getUserId() == null) dto.setUserId(UserTokenContext.getUserIdInString());
        if (dto.getVehicleType() == null) dto.setVehicleType(1);
        if (dto.getIsExpedited() == null) dto.setIsExpedited(0);
        if (dto.getIsReservation() == null) dto.setIsReservation(0);
        OrderCreationInput.validate(dto);
        PreparedOrderCreation ticket = creationStore.claim(dto.getUserId(), dto.getCreationKey(),
                OrderCreationInput.fingerprint(dto, objectMapper));
        if (ticket.committed()) return ticket;
        try { return ticket.prepared(prepareNewOrder(dto)); }
        catch (RuntimeException failure) {
            try { creationStore.preparationFailed(ticket); }
            catch (RuntimeException release) { failure.addSuppressed(release); log.warn("下单准备租约释放失败: type={}", release.getClass().getSimpleName()); }
            throw failure;
        }
    }

    /** 外层任务事务可以和订单、幂等引用及发布待办一起提交。 */
    @Override public String commitOrderCreation(PreparedOrderCreation prepared) { return creationStore.commit(prepared); }

    /** 地理编码与路线准备在行锁事务之外完成，任何外部错误都不能生成可提交订单。 */
    private RideOrder prepareNewOrder(CreateOrderDTO dto) {
        // 调用 DTO 的校验与补充方法
        CreateOrderDTO.ValidationResult result = dto.validateAndSupplement(amapGeoRegeoService);

        if (!result.isComplete()) {
            throw new IllegalArgumentException("订单信息不完整，缺失: " + result.missingFields());
        }
        // 输出警告信息（如地址通过逆地理编码补充）
        for (String warning : result.warnings()) {
            log.warn("订单创建警告: {}", warning);
        }

        // 使用补充后的DTO
        CreateOrderDTO validatedDto = result.supplementedDTO();
        boolean needRoutePlan = (normalizeText(validatedDto.getMongoTraceId()) == null
                || validatedDto.getEstDistance() == null
                || validatedDto.getEstPrice() == null
                || validatedDto.getRadio() == null);
        if (needRoutePlan) {
            if (validatedDto.getStartLat() == null || validatedDto.getStartLng() == null
                    || validatedDto.getEndLat() == null || validatedDto.getEndLng() == null) {
                throw new IllegalArgumentException("起终点经纬度不能为空");
            }
            var estRoute = amapRouteService.getDrivingRouteEst(
                    validatedDto.getStartLng().doubleValue(),
                    validatedDto.getStartLat().doubleValue(),
                    validatedDto.getEndLng().doubleValue(),
                    validatedDto.getEndLat().doubleValue());
            if (estRoute == null || estRoute.getEstKm() == null || estRoute.getEstTime() == null) {
                throw new BusinessException(502, "路径规划失败：返回里程/时间为空");
            }
            if (!estRoute.getEstKm().matches("[0-9]{1,18}(\\.[0-9]{1,12})?")
                    || !estRoute.getEstTime().matches("[0-9]{1,18}(\\.[0-9]{1,12})?"))
                throw new BusinessException(502, "路径规划返回的里程或耗时格式非法");
            String traceId = normalizeText(validatedDto.getMongoTraceId());
            if (traceId == null) {
                traceId = UUID.randomUUID().toString();
            }
            validatedDto.setMongoTraceId(traceId);
            try {
                validatedDto.setEstDistance(new BigDecimal(estRoute.getEstKm()));
            } catch (Exception e) {
                throw new BusinessException(502, "路径规划失败：里程格式异常", e);
            }
            PriceEstimateVO estPrice = calculatePrice(
                    estRoute.getEstKm(),
                    estRoute.getEstTime(),
                    validatedDto.getVehicleType(),
                    validatedDto.getIsExpedited());
            validatedDto.setEstPrice(estPrice.getEstPrice());
            validatedDto.setRadio(estPrice.getEstPriceRadio());
            OrderCreationInput.validate(validatedDto);
            orderRouteService.addOrder(traceId, estRoute);
        }
        String startAddress = normalizeText(validatedDto.getStartAddress());
        String endAddress = normalizeText(validatedDto.getEndAddress());
        if (startAddress == null || endAddress == null) throw new BusinessException(502, "未取得有效的起终点地址，请明确提供地址");

        OrderCreationInput.validate(validatedDto);
        Long orderId = orderIds.nextId();
        RideOrder order = RideOrder.builder()
                .orderId(orderId)
                .userId(convertToLong(validatedDto.getUserId()))
                .driverId(null)
                .mongoTraceId(normalizeText(validatedDto.getMongoTraceId()))
                .vehicleType(validatedDto.getVehicleType() == null ? 1 : validatedDto.getVehicleType())
                .isReservation(validatedDto.getIsReservation())
                .isExpedited(validatedDto.getIsExpedited() == null ? 0 : validatedDto.getIsExpedited())
                .safetyCode(generateSafetyCode())
                .orderStatus(RideOrderStatus.CREATED.getCode())
                .cancelRole(null)
                .cancelReason(null)
                .createTime(LocalDateTime.now())
                .scheduledTime(validatedDto.getScheduledTime())
                .driverAcceptTime(null)
                .driverArriveTime(null)
                .pickupTime(null)
                .finishTime(null)
                .payTime(null)
                .startAddress(startAddress)
                .startLat(validatedDto.getStartLat())
                .startLng(validatedDto.getStartLng())
                .endAddress(endAddress)
                .endLat(validatedDto.getEndLat())
                .endLng(validatedDto.getEndLng())
                .estDistance(validatedDto.getEstDistance())
                .realDistance(null)
                .estPrice(validatedDto.getEstPrice())
                .realPrice(null)
                .priceBase(BigDecimal.ZERO)
                .priceTime(BigDecimal.ZERO)
                .priceDistance(BigDecimal.ZERO)
                .priceExpedited(BigDecimal.ZERO)
                .priceRadio(validatedDto.getRadio() == null ? BigDecimal.ZERO : validatedDto.getRadio())
                .updateTime(LocalDateTime.now())
                .isDeleted(0)
                .build();

        return order;
    }

    /** 热点订单立即尝试锁；司机占用、订单归属与到达检查在同一数据库事务中提交。 */
    @Override
    public Boolean driverAcceptOrder(String orderId, String driverId, BigDecimal currentLat, BigDecimal currentLng) {
        requireOperatorId(driverId);
        return withOrderLock(orderId, 0, () -> {
            OrderGrabService.GrabResult grabbed = orderGrabService.tryGrab(orderId, driverId);
            if (grabbed != OrderGrabService.GrabResult.SUCCESS) throw new BusinessException(409, grabFailureMessage(grabbed));
            try {
                return driverOrders.transaction(orderId, () -> {
                    driverOrders.reserve(driverId, orderId);
                    LocalDateTime now = LocalDateTime.now();
                    int updated = rideOrderMapper.update(null, new LambdaUpdateWrapper<RideOrder>()
                            .eq(RideOrder::getOrderId, orderId).eq(RideOrder::getIsDeleted, 0)
                            .eq(RideOrder::getOrderStatus, RideOrderStatus.CREATED.getCode()).isNull(RideOrder::getDriverId)
                            .set(RideOrder::getDriverId, requireOperatorId(driverId))
                            .set(RideOrder::getOrderStatus, RideOrderStatus.DRIVER_ACCEPTED.getCode())
                            .set(RideOrder::getDriverAcceptTime, now).set(RideOrder::getUpdateTime, now));
                    if (updated != 1) throw new BusinessException(409, "订单已被接走或取消");
                    orderDelayQueue.scheduleAt(orderId, now.plusMinutes(timeoutProperties.getArriveTimeoutMinutes()));
                    driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderId, RideOrderStatus.DRIVER_ACCEPTED.getCode()));
                    driverOrders.afterCommit(() -> orderGrabService.reconcileOwnedGrab(driverId, orderId));
                    driverOrders.afterCommit(() -> orderGeoPool.remove(orderId));
                    if (currentLng != null && currentLat != null)
                        driverOrders.afterCommit(() -> driverGeoIndex.refreshIfExist(driverId, currentLng, currentLat));
                    return true;
                });
            } catch (RuntimeException failure) {
                // 提交结果不确定时先读权威占用；无法核对则保留缓存位，绝不盲目释放。
                try { orderGrabService.reconcileOwnedGrab(driverId, orderId); orderGrabService.refreshOrderStatus(orderId); }
                catch (RuntimeException reconcile) { log.warn("接单失败后的状态核对不可用: type={}", reconcile.getClass().getSimpleName()); }
                throw failure;
            }
        });
    }

    /** 锁减少同订单的竞争工作，数据库行锁和条件更新仍负责最终状态与占用约束。 */
    private <T> T withOrderLock(String orderId, Supplier<T> action) {
        return withOrderLock(orderId, ORDER_LOCK_WAIT_SECONDS, action);
    }
    /** 无固定十秒租约；看门狗续期避免慢缓存收尾与后续流转重叠，抢单入口等待为零。 */
    private <T> T withOrderLock(String orderId, long waitSeconds, Supplier<T> action) {
        requireOperatorId(orderId);
        RLock lock = redissonClient.getLock(RedisKeyConstants.orderLockKey(orderId));
        boolean acquired;
        try { acquired = lock.tryLock(waitSeconds, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new BusinessException(409, "订单操作已中断，请稍后重试");
        }
        if (!acquired) throw new BusinessException(409, "订单正在处理中，请稍后重试");
        try { return action.get(); }
        finally {
            // unlock 本身原子核对持有者；缓存失联或租约失效不能覆盖业务结果与原始事务异常。
            try { lock.unlock(); }
            catch (RuntimeException failure) {
                log.warn("订单锁释放失败: orderId={}, type={}", orderId, failure.getClass().getSimpleName());
            }
        }
    }

    /**
     * 抢单预检失败的用户提示
     */
    private String grabFailureMessage(OrderGrabService.GrabResult result) {
        return switch (result) {
            case ORDER_NOT_FOUND -> "订单不存在";
            case DRIVER_BUSY -> "司机已有未结束订单，无法接单";
            case ORDER_NOT_GRABBABLE -> "订单已被其他司机接走或已取消";
            default -> "接单失败，请刷新后重试";
        };
    }

    /** 到达更新与撤销到达检查共用事务，缓存收尾失败不影响已提交状态。 */
    @Override
    public Boolean driverArriveStart(String orderId, String driverId) {
        Long driver = requireOperatorId(driverId);
        return withOrderLock(orderId, () -> driverOrders.transaction(orderId, () -> {
            LocalDateTime now = LocalDateTime.now();
            int updated = rideOrderMapper.update(null, new LambdaUpdateWrapper<RideOrder>()
                    .eq(RideOrder::getOrderId, orderId).eq(RideOrder::getIsDeleted, 0)
                    .eq(RideOrder::getDriverId, driver).eq(RideOrder::getOrderStatus, RideOrderStatus.DRIVER_ACCEPTED.getCode())
                    .set(RideOrder::getOrderStatus, RideOrderStatus.DRIVER_ARRIVED.getCode())
                    .set(RideOrder::getDriverArriveTime, now).set(RideOrder::getUpdateTime, now));
            if (updated > 0) {
                orderDelayQueue.cancel(orderId);
                driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderId, RideOrderStatus.DRIVER_ARRIVED.getCode()));
            }
            return updated > 0;
        }));
    }

    /** 开始行程仍要求当前司机和到达状态，数据库行锁保护生命周期更新。 */
    @Override
    public Boolean startRide(String orderId, String driverId) {
        Long driver = requireOperatorId(driverId);
        return withOrderLock(orderId, () -> driverOrders.transaction(orderId, () -> {
            LocalDateTime now = LocalDateTime.now();
            int updated = rideOrderMapper.update(null, new LambdaUpdateWrapper<RideOrder>()
                    .eq(RideOrder::getOrderId, orderId).eq(RideOrder::getIsDeleted, 0)
                    .eq(RideOrder::getDriverId, driver).eq(RideOrder::getOrderStatus, RideOrderStatus.DRIVER_ARRIVED.getCode())
                    .set(RideOrder::getOrderStatus, RideOrderStatus.IN_TRIP.getCode())
                    .set(RideOrder::getPickupTime, now).set(RideOrder::getUpdateTime, now));
            if (updated > 0) driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderId, RideOrderStatus.IN_TRIP.getCode()));
            return updated > 0;
        }));
    }

    @Override
    public void updateTraceId(String orderId, String traceId) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId不能为空");
        }
        String normalized = normalizeText(traceId);
        if (normalized == null) {
            throw new IllegalArgumentException("traceId不能为空");
        }

        int updated = rideOrderMapper.update(null,
                new LambdaUpdateWrapper<RideOrder>()
                        .eq(RideOrder::getOrderId, orderId)
                        .eq(RideOrder::getIsDeleted, 0)
                        .set(RideOrder::getMongoTraceId, normalized)
                        .set(RideOrder::getUpdateTime, LocalDateTime.now()));

        if (updated <= 0) {
            throw new BusinessException(404, "订单不存在");
        }
    }

    @Override
    public OrderBillVO finishRide(String orderId, String driverId, BigDecimal endLat, BigDecimal endLng,
            String endAddress, String realPolyline, LocalDateTime arriveTime) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId不能为空");
        }
        if (driverId == null || driverId.isBlank()) {
            throw new IllegalArgumentException("driverId不能为空");
        }

        return withOrderLock(orderId, () -> finishRideUnderLock(
                orderId, driverId, endLat, endLng, endAddress, realPolyline, arriveTime));
    }

    /**
     * {@link #finishRide} 的临界区实现
     */
    private OrderBillVO finishRideUnderLock(String orderId, String driverId, BigDecimal endLat, BigDecimal endLng,
            String endAddress, String realPolyline, LocalDateTime arriveTime) {
        RideOrder order = getRequiredOrder(orderId);
        Long driverIdLong = convertToLong(driverId);
        if (order.getDriverId() == null || !order.getDriverId().equals(driverIdLong)) {
            throw new BusinessException(403, "无权限操作该订单");
        }
        if (order.getOrderStatus() == null || order.getOrderStatus() != RideOrderStatus.IN_TRIP.getCode()) {
            throw new BusinessException(400, "订单状态不允许结束行程");
        }

        String normalizedPolyline = normalizeText(realPolyline);
        if (normalizedPolyline == null) {
            throw new IllegalArgumentException("realPolyline不能为空");
        }

        String traceId = order.getMongoTraceId();
        if (traceId == null || traceId.isBlank()) {
            throw new BusinessException(400, "订单未关联轨迹会话");
        }
        orderRouteService.updateRealPolyline(traceId, normalizedPolyline);

        LocalDateTime now = LocalDateTime.now();
        LocalDateTime finishTime = arriveTime != null ? arriveTime : now;

        // 计算实际里程
        BigDecimal finalEndLat = endLat != null ? endLat : order.getEndLat();
        BigDecimal finalEndLng = endLng != null ? endLng : order.getEndLng();
        BigDecimal realDistance = calcPolylineDistanceKm(normalizedPolyline);
        if (realDistance == null
                && order.getStartLat() != null
                && order.getStartLng() != null
                && finalEndLat != null
                && finalEndLng != null) {
            realDistance = haversineKm(order.getStartLat(), order.getStartLng(), finalEndLat, finalEndLng)
                    .setScale(2, RoundingMode.HALF_UP);
        }

        // 计算实际时长（秒）
        long durationSec = 0;
        if (order.getPickupTime() != null) {
            durationSec = java.time.Duration.between(order.getPickupTime(), finishTime).getSeconds();
        }

        // 使用计价规则计算实际价格
        PriceEstimateVO priceVO = calculatePrice(
                realDistance == null ? null : realDistance.toPlainString(),
                String.valueOf(durationSec),
                order.getVehicleType(),
                order.getIsExpedited()
        );

        BigDecimal realPrice = priceVO.getEstPrice();
        BigDecimal priceBase = priceVO.getEstPriceBase();
        BigDecimal priceTime = priceVO.getEstPriceTime();
        BigDecimal priceDistance = priceVO.getEstPriceDistance();
        BigDecimal priceExpedited = priceVO.getEstPriceExpedited();
        BigDecimal priceRadio = priceVO.getEstPriceRadio();

        LambdaUpdateWrapper<RideOrder> uw = new LambdaUpdateWrapper<RideOrder>()
                .eq(RideOrder::getOrderId, orderId)
                .eq(RideOrder::getIsDeleted, 0)
                .eq(RideOrder::getDriverId, driverIdLong)
                .eq(RideOrder::getOrderStatus, RideOrderStatus.IN_TRIP.getCode())
                .set(RideOrder::getOrderStatus, RideOrderStatus.FINISHED_WAIT_PAY.getCode())
                .set(RideOrder::getFinishTime, finishTime)
                .set(RideOrder::getRealPrice, realPrice)
                .set(RideOrder::getPriceBase, priceBase)
                .set(RideOrder::getPriceTime, priceTime)
                .set(RideOrder::getPriceDistance, priceDistance)
                .set(RideOrder::getPriceExpedited, priceExpedited)
                .set(RideOrder::getPriceRadio, priceRadio)
                .set(RideOrder::getRealDistance, realDistance)
                .set(RideOrder::getUpdateTime, now);

        String normalizedEndAddress = normalizeText(endAddress);
        if (endLat != null) {
            uw.set(RideOrder::getEndLat, endLat);
        }
        if (endLng != null) {
            uw.set(RideOrder::getEndLng, endLng);
        }
        if (normalizedEndAddress != null) {
            uw.set(RideOrder::getEndAddress, normalizedEndAddress);
        }

        driverOrders.transaction(orderId, () -> {
            if (rideOrderMapper.update(null, uw) != 1) throw new BusinessException(409, "订单状态已变化，请刷新后重试");
            driverOrders.release(driverId, orderId);
            orderDelayQueue.scheduleAt(orderId, finishTime.plusMinutes(timeoutProperties.getPayTimeoutMinutes()));
            driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderId, RideOrderStatus.FINISHED_WAIT_PAY.getCode()));
            driverOrders.afterCommit(() -> orderGrabService.releaseDriver(driverId, orderId));
            return null;
        });

        return OrderBillVO.builder()
                .orderId(orderId != null ? orderId.toString() : null)
                .realPrice(realPrice)
                .priceBase(priceBase)
                .priceTime(priceTime)
                .priceDistance(priceDistance)
                .priceExpedited(priceExpedited)
                .priceRadio(priceRadio)
                .build();
    }

    /** 支付身份从服务端传入，归属条件参与实际 UPDATE，不能只依赖入口的登录校验。 */
    @Override
    public Boolean payOrder(String orderId, String payerId, Integer payChannel, String tradeNo) {
        Long payer = requireOperatorId(payerId);
        if ((payChannel != null && payChannel <= 0) || (tradeNo != null && (tradeNo.length() > 128
                || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(tradeNo)
                || tradeNo.codePoints().anyMatch(Character::isISOControl))))
            throw new IllegalArgumentException("支付渠道或交易号格式非法");
        return driverOrders.transaction(orderId, () -> {
            RideOrder payable = getRequiredOrder(orderId);
            if (!Objects.equals(payable.getUserId(), payer)) throw new BusinessException(403, "只能支付自己的订单");
            LocalDateTime now = LocalDateTime.now();
            int updated = rideOrderMapper.update(null, new LambdaUpdateWrapper<RideOrder>()
                    .eq(RideOrder::getOrderId, orderId).eq(RideOrder::getIsDeleted, 0).eq(RideOrder::getUserId, payer)
                    .eq(RideOrder::getOrderStatus, RideOrderStatus.FINISHED_WAIT_PAY.getCode())
                    .set(RideOrder::getOrderStatus, RideOrderStatus.PAID.getCode())
                    .set(RideOrder::getPayTime, now).set(RideOrder::getUpdateTime, now));
            if (updated > 0) {
                orderDelayQueue.cancel(orderId);
                driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderId, RideOrderStatus.PAID.getCode()));
            }
            return updated > 0;
        });
    }

    @Override
    public String cancelOrder(String orderId, String operatorId, UserRole operatorRole, String cancelReason) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId不能为空");
        }
        if (operatorId == null || operatorId.isBlank()) {
            throw new IllegalArgumentException("operatorId不能为空");
        }
        if (operatorRole == null) {
            throw new IllegalArgumentException("取消操作者角色不能为空");
        }
        String normalizedReason = normalizeText(cancelReason);
        if (normalizedReason != null && (normalizedReason.length() > 255
                || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(normalizedReason)
                || normalizedReason.codePoints().anyMatch(Character::isISOControl)))
            throw new IllegalArgumentException("取消原因格式非法或超过 255 字符");
        // 取消同样属于订单状态机的一环，且它的"读状态 → 校验身份/可取消性 → 计违约金 → 条件更新"
        // 会与 finishRide 直接竞争：司机在临界窗口内结束行程时，这里的条件更新会静默失败，
        // 而调用方拿回的仍是一个看似成功的违约金数字。纳入同一把锁即可消除该窗口。
        return withOrderLock(orderId, () -> driverOrders.transaction(orderId, () -> cancelOrderUnderLock(orderId, operatorId, operatorRole, normalizedReason)));
    }

    /**
     * {@link #cancelOrder} 的临界区实现
     */
    private String cancelOrderUnderLock(String orderId, String operatorId, UserRole operatorRole, String normalizedReason) {
        RideOrder order = getRequiredOrder(orderId);
        Integer status = order.getOrderStatus();
        if (status == null) {
            throw new BusinessException(400, "订单状态异常");
        }
        if (RideOrderStatus.PAID.getCode() == status || RideOrderStatus.CANCELLED.getCode() == status) {
            throw new BusinessException(400, "当前订单状态不允许取消");
        }
        // 已进入结算阶段默认不允许取消（可后续扩展为退款/申诉流程）
        if (status >= RideOrderStatus.FINISHED_WAIT_PAY.getCode()) {
            throw new BusinessException(400, "当前订单状态不允许取消");
        }

        Long operatorIdLong = convertToLong(operatorId);

        // 取消身份来自服务端角色；管理员才可执行平台取消，其他角色必须属于订单。
        int cancelRole = operatorRole == UserRole.ADMIN ? 3 : operatorRole == UserRole.DRIVER ? 2 : 1;

        // 身份校验：根据 cancelRole 校验 operatorId 是否匹配订单
        switch (cancelRole) {
            case 1 -> { // 用户
                if (order.getUserId() == null || !order.getUserId().equals(operatorIdLong)) {
                    throw new BusinessException(403, "只能取消自己的订单");
                }
                if (status > RideOrderStatus.USER_MAX_CANCEL_STATUS) {
                    throw new BusinessException(400, "行程已开始，无法取消");
                }
            }
            case 2 -> { // 司机
                if (order.getDriverId() == null || !order.getDriverId().equals(operatorIdLong)) {
                    throw new BusinessException(403, "只能取消自己接单的订单");
                }
                if (status < RideOrderStatus.DRIVER_MIN_CANCEL_STATUS) {
                    throw new BusinessException(400, "还未接单，无法取消");
                }
            }
            case 3 -> { // 系统
                // 系统无限制
            }
            default -> throw new BusinessException(400, "无效的取消角色");
        }

        // 计算违约金（仅用户取消且司机已接单时）
        BigDecimal cancelFee = BigDecimal.ZERO;
        if (cancelRole == 1 && order.getDriverId() != null) {
            LocalDateTime acceptTime = order.getDriverAcceptTime();
            if (acceptTime != null) {
                long minutes = java.time.Duration.between(acceptTime, LocalDateTime.now()).toMinutes();
                if (minutes > 5) {
                    cancelFee = calcCancelFee(minutes);
                }
            }
        }

        LocalDateTime now = LocalDateTime.now();
        int updated = rideOrderMapper.update(null,
                new LambdaUpdateWrapper<RideOrder>()
                        .eq(RideOrder::getOrderId, orderId)
                        .eq(RideOrder::getIsDeleted, 0)
                        .eq(RideOrder::getOrderStatus, status)
                        .set(RideOrder::getOrderStatus, RideOrderStatus.CANCELLED.getCode())
                        .set(RideOrder::getCancelRole, cancelRole)
                        .set(RideOrder::getCancelReason, normalizedReason)
                        .set(RideOrder::getRealPrice, cancelFee)
                        .set(RideOrder::getPriceBase, BigDecimal.ZERO)
                        .set(RideOrder::getPriceTime, BigDecimal.ZERO)
                        .set(RideOrder::getPriceDistance, BigDecimal.ZERO)
                        .set(RideOrder::getPriceExpedited, BigDecimal.ZERO)
                        .set(RideOrder::getUpdateTime, now));

        if (updated != 1) throw new BusinessException(409, "订单状态已变化，请刷新后重试");
        if (order.getDriverId() != null) {
            driverOrders.release(order.getDriverId().toString(), orderId);
            driverOrders.afterCommit(() -> orderGrabService.releaseDriver(order.getDriverId().toString(), orderId));
        }
        orderDelayQueue.cancel(orderId);
        driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderId, RideOrderStatus.CANCELLED.getCode()));
        driverOrders.afterCommit(() -> orderGeoPool.remove(orderId));

        return cancelFee.toPlainString();
    }

    /** 领取身份与订单状态在同一事务内重读，旧实例失权后不能执行系统取消或回池。 */
    @Override
    public void handleTimeoutOrder(OrderDelayQueue.Claim claim) {
        String orderId = claim.orderId();
        withOrderLock(orderId, () -> driverOrders.transaction(orderId, () -> {
            orderDelayQueue.requireLive(claim);
            RideOrder order = getRequiredOrder(orderId);
            RideOrderStatus status = RideOrderStatus.fromCode(order.getOrderStatus());
            LocalDateTime now = LocalDateTime.now();
            switch (status) {
                case CREATED -> handleAcceptTimeout(order, now);
                case DRIVER_ACCEPTED -> handleArriveTimeout(order, now);
                case FINISHED_WAIT_PAY -> handlePayTimeout(order, now);
                default -> orderDelayQueue.cancel(orderId);
            }
            return null;
        }));
    }

    /**
     * 场景一：下单后长时间无人接单 → 系统自动取消
     * <p>
     * 锚点取 {@code updateTime} 而非 {@code createTime}：订单被重新放回车池
     * （见 {@link #handleArriveTimeout}）时会刷新 updateTime，接单倒计时随之重新计起，
     * 无需额外字段记录"何时回到池中"。
     */
    private void handleAcceptTimeout(RideOrder order, LocalDateTime now) {
        LocalDateTime anchor = order.getUpdateTime() != null ? order.getUpdateTime() : order.getCreateTime();
        LocalDateTime deadline = plusMinutes(anchor, timeoutProperties.getAcceptTimeoutMinutes());
        if (deadline == null) {
            return;
        }
        if (now.isBefore(deadline)) {
            reschedule(order.getOrderId().toString(), deadline, now);
            return;
        }
        log.info("订单超时无人接单，系统自动取消: orderId={}", order.getOrderId());
        systemCancel(order, RideOrderStatus.CREATED.getCode(),
                "超时无人接单，系统自动取消");
    }

    /**
     * 场景二：司机接单后长时间未到达起点 → 释放订单回池
     * <p>
     * 与另外两个场景不同，这里不取消订单，只把订单退回"待接单"并释放司机，
     * 让其他司机有机会接单 —— 乘客的诉求是打到车，不是被取消。
     * <p>
     * 需要说明的是，这个动作本身是可重复的：退回池中后若又被接单且再次超时，
     * 会再退回一次。它不会形成紧凑循环 —— 每一轮都要消耗一整个到点阈值，
     * 且每一轮都释放了一名司机并把订单重新暴露给其他人；真正需要"最多退回几次"
     * 这种硬上限的话，那应当是一个随订单持久化的字段，而不是只存在于 Redis 的计数器
     * （Redis 一旦被清空，计数器会凭空归零，上限形同虚设）。
     */
    private void handleArriveTimeout(RideOrder order, LocalDateTime now) {
        LocalDateTime deadline = plusMinutes(order.getDriverAcceptTime(), timeoutProperties.getArriveTimeoutMinutes());
        if (deadline == null) {
            // 没有接单时间说明订单状态与数据不自洽，撤掉待办避免反复空转
            orderDelayQueue.cancel(order.getOrderId().toString());
            return;
        }
        if (now.isBefore(deadline)) {
            reschedule(order.getOrderId().toString(), deadline, now);
            return;
        }
        if (order.getDriverId() == null) {
            orderDelayQueue.cancel(order.getOrderId().toString());
            return;
        }

        int updated = rideOrderMapper.update(null, new LambdaUpdateWrapper<RideOrder>()
                .eq(RideOrder::getOrderId, order.getOrderId())
                .eq(RideOrder::getIsDeleted, 0)
                .eq(RideOrder::getOrderStatus, RideOrderStatus.DRIVER_ACCEPTED.getCode())
                .eq(RideOrder::getDriverId, order.getDriverId())
                .set(RideOrder::getDriverId, null)
                .set(RideOrder::getDriverAcceptTime, null)
                .set(RideOrder::getOrderStatus, RideOrderStatus.CREATED.getCode())
                .set(RideOrder::getUpdateTime, now));
        if (updated <= 0) {
            // 司机在临界窗口内推进了状态（已到达/开始行程），本次无需释放
            return;
        }

        String orderIdStr = order.getOrderId().toString();
        driverOrders.release(order.getDriverId().toString(), orderIdStr);
        orderDelayQueue.scheduleAt(orderIdStr, now.plusMinutes(timeoutProperties.getAcceptTimeoutMinutes()));
        driverOrders.afterCommit(() -> orderGrabService.releaseDriver(order.getDriverId().toString(), orderIdStr));
        driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderIdStr, RideOrderStatus.CREATED.getCode()));
        driverOrders.afterCommit(() -> orderGeoPool.add(orderIdStr, order.getStartLng(), order.getStartLat()));
        log.info("司机超时未到达，订单已退回车池: orderId={}, driverId={}", orderIdStr, order.getDriverId());
    }

    /**
     * 场景三：行程结束后长时间未支付 → 系统自动关单
     * <p>
     * 保留 {@code realPrice} 等计价字段：账单已经产生，关单只表示本单流程终止，
     * 金额仍需留在库里供后续对账/申诉使用。
     */
    private void handlePayTimeout(RideOrder order, LocalDateTime now) {
        LocalDateTime deadline = plusMinutes(order.getFinishTime(), timeoutProperties.getPayTimeoutMinutes());
        if (deadline == null) {
            orderDelayQueue.cancel(order.getOrderId().toString());
            return;
        }
        if (now.isBefore(deadline)) {
            reschedule(order.getOrderId().toString(), deadline, now);
            return;
        }
        log.info("订单超时未支付，系统自动关单: orderId={}", order.getOrderId());
        systemCancel(order, RideOrderStatus.FINISHED_WAIT_PAY.getCode(),
                "超时未支付，系统自动关单");
    }

    /**
     * 系统侧取消订单（cancelRole = 3）
     * <p>
     * 带上"期望状态"做条件更新：只有订单仍停留在超时判定所针对的状态时才落地，
     * 从而与用户的正常操作（支付、主动取消）天然互斥 —— 谁先到达谁生效。
     *
     * @param order          超时前的订单快照
     * @param expectedStatus 期望仍处于的状态码
     * @param reason         取消原因
     */
    private void systemCancel(RideOrder order, int expectedStatus, String reason) {
        String orderId = order.getOrderId().toString();
        LocalDateTime now = LocalDateTime.now();
        int updated = rideOrderMapper.update(null,
                new LambdaUpdateWrapper<RideOrder>()
                        .eq(RideOrder::getOrderId, order.getOrderId())
                        .eq(RideOrder::getIsDeleted, 0)
                        .eq(RideOrder::getOrderStatus, expectedStatus)
                        .set(RideOrder::getOrderStatus, RideOrderStatus.CANCELLED.getCode())
                        .set(RideOrder::getCancelRole, 3)
                        .set(RideOrder::getCancelReason, reason)
                        .set(RideOrder::getUpdateTime, now));
        if (updated <= 0) {
            // 状态已被其他操作推进，超时任务让位
            return;
        }

        orderDelayQueue.cancel(orderId);
        if (order.getDriverId() != null) {
            driverOrders.release(order.getDriverId().toString(), orderId);
            driverOrders.afterCommit(() -> orderGrabService.releaseDriver(order.getDriverId().toString(), orderId));
        }
        driverOrders.afterCommit(() -> orderGrabService.syncOrderStatus(orderId, RideOrderStatus.CANCELLED.getCode()));
        driverOrders.afterCommit(() -> orderGeoPool.remove(orderId));
    }

    /**
     * 按分钟偏移计算一个时间点；锚点为空时返回 null
     */
    private LocalDateTime plusMinutes(LocalDateTime anchor, long minutes) {
        return anchor == null ? null : anchor.plusMinutes(minutes);
    }

    /**
     * 任务已认领但尚未真正到期时，按正确的到期时间重新入队
     * <p>
     * 认领即代表条目已从 ZSet 移除，若不补回，这条待办就永久丢失了。
     */
    private void reschedule(String orderId, LocalDateTime deadline, LocalDateTime now) {
        orderDelayQueue.scheduleAt(orderId, deadline);
    }

    /**
     * 计算取消订单违约金
     * <p>
     * 规则：超过5分钟后，按"基础5元 + 超出分钟×0.5元"计算，最高20元
     *
     * @param acceptedMinutes 司机已接单分钟数
     * @return 违约金金额
     */
    private BigDecimal calcCancelFee(long acceptedMinutes) {
        long over = Math.max(0, acceptedMinutes - 5);
        BigDecimal fee = new BigDecimal("5.00").add(new BigDecimal(over).multiply(new BigDecimal("0.50")));
        if (fee.compareTo(new BigDecimal("20.00")) > 0) {
            fee = new BigDecimal("20.00");
        }
        return fee.setScale(2, RoundingMode.HALF_UP);
    }

    @Override
    public RideOrderVO getOrderDetail(String orderId) {
        return getOrderDetail(orderId, UserTokenContext.getUserIdInString(),
                UserRole.fromString(UserTokenContext.getRole()));
    }

    @Override
    public RideOrderVO getOrderDetail(String orderId, String operatorId, UserRole operatorRole) {
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId不能为空");
        }
        RideOrder order = getRequiredOrder(orderId);
        assertCanViewOrder(order, operatorId, operatorRole);
        OrderRoute routeLine = orderRouteService.getByTraceId(order.getMongoTraceId());
        return toDetailVO(order, routeLine);
    }

    private void assertCanViewOrder(RideOrder order, String operatorId, UserRole operatorRole) {
        UserRole role = operatorRole == null ? UserRole.USER : operatorRole;
        switch (role) {
            case ADMIN, SUPPORT -> {
                // admin/support can view all orders
            }
            case DRIVER -> {
                Long currentUserId = requireOperatorId(operatorId);
                if (order.getDriverId() == null || !order.getDriverId().equals(currentUserId)) {
                    throw new BusinessException(403, "无权限查看该订单");
                }
            }
            default -> {
                Long currentUserId = requireOperatorId(operatorId);
                if (order.getUserId() == null || !order.getUserId().equals(currentUserId)) {
                    throw new BusinessException(403, "无权限查看该订单");
                }
            }
        }
    }

    private Long requireOperatorId(String operatorId) {
        if (operatorId == null || operatorId.isBlank()) {
            throw new BusinessException(403, "无权限查看该订单");
        }
        return convertToLong(operatorId);
    }

    @Override
    public PageResult<RideOrderVO> getOrderHistoryPage(Integer page, Integer size, List<Integer> statusList) {
        int p = page == null ? 1 : page;
        int s = size == null ? 10 : size;
        if (p <= 0 || s <= 0) {
            throw new IllegalArgumentException("page/size必须为正数");
        }

        Long currentUserId = UserTokenContext.getUserIdInLong();
        UserRole role = UserRole.fromString(UserTokenContext.getRole());

        LambdaQueryWrapper<RideOrder> qw = new LambdaQueryWrapper<RideOrder>()
                .eq(RideOrder::getIsDeleted, 0);
        if (statusList != null && !statusList.isEmpty()) {
            qw.in(RideOrder::getOrderStatus, statusList);
        }

        switch (role) {
            case DRIVER -> qw.eq(RideOrder::getDriverId, currentUserId);
            case ADMIN, SUPPORT -> {
                // admin/support can view all orders
            }
            default -> qw.eq(RideOrder::getUserId, currentUserId);
        }

        return queryOrderPage(qw, p, s);
    }

    @Override
    public PageResult<RideOrderVO> getPassengerOrderHistory(String userId, Integer page, Integer size,
                                                            List<Integer> statusList) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("userId不能为空");
        }
        int p = page == null ? 1 : page;
        int s = size == null ? 10 : size;
        if (p <= 0 || s <= 0) {
            throw new IllegalArgumentException("page/size必须为正数");
        }

        Long userIdLong = convertToLong(userId);
        LambdaQueryWrapper<RideOrder> qw = new LambdaQueryWrapper<RideOrder>()
                .eq(RideOrder::getUserId, userIdLong)
                .eq(RideOrder::getIsDeleted, 0);
        if (statusList != null && !statusList.isEmpty()) {
            qw.in(RideOrder::getOrderStatus, statusList);
        }

        return queryOrderPage(qw, p, s);
    }

    @Override
    public List<String> getUserInTripOrderIds() {
        Long userId = UserTokenContext.getUserIdInLong();
        if (userId == null) {
            throw new BusinessException(403, "无权限查询该用户订单");
        }
        LambdaQueryWrapper<RideOrder> qw = new LambdaQueryWrapper<RideOrder>()
                .select(RideOrder::getOrderId)
                .eq(RideOrder::getUserId, userId)
                .eq(RideOrder::getIsDeleted, 0)
                .notIn(RideOrder::getOrderStatus, List.of(
                        RideOrderStatus.PAID.getCode(),
                        RideOrderStatus.CANCELLED.getCode()))
                .orderByDesc(RideOrder::getCreateTime);

        return rideOrderMapper.selectList(qw).stream()
                .map(RideOrder::getOrderId)
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .toList();
    }

    @Override
    public List<RideOrderVO> getDriverOrderTasks(String driverId, Boolean isFinished) {
        if (driverId == null || driverId.isBlank()) {
            throw new IllegalArgumentException("driverId不能为空");
        }

        Long driverIdLong = convertToLong(driverId);
        LambdaQueryWrapper<RideOrder> qw = new LambdaQueryWrapper<RideOrder>()
                .eq(RideOrder::getDriverId, driverIdLong)
                .eq(RideOrder::getIsDeleted, 0);

        if (Boolean.TRUE.equals(isFinished)) {
            LocalDate today = LocalDate.now();
            LocalDateTime start = today.atStartOfDay();
            LocalDateTime end = today.plusDays(1).atStartOfDay();
            qw.in(RideOrder::getOrderStatus, List.of(
                    RideOrderStatus.FINISHED_WAIT_PAY.getCode(),
                    RideOrderStatus.PAID.getCode()))
                    .ge(RideOrder::getFinishTime, start)
                    .lt(RideOrder::getFinishTime, end)
                    .orderByDesc(RideOrder::getFinishTime);
        } else {
            qw.in(RideOrder::getOrderStatus, List.of(
                    RideOrderStatus.DRIVER_ACCEPTED.getCode(),
                    RideOrderStatus.DRIVER_ARRIVED.getCode(),
                    RideOrderStatus.IN_TRIP.getCode(),
                    RideOrderStatus.FINISHED_WAIT_PAY.getCode()))
                    .orderByDesc(RideOrder::getUpdateTime);
        }

        return rideOrderMapper.selectList(qw).stream().map(this::toVO).toList();
    }

    /**
     * 司机端"附近订单"查询
     * <p>
     * 原实现是纯 DB 的时间排序，司机看到的是"最新发布的订单"；对出租车业务来说
     * 真正需要的是"离我最近的订单"。这里改成以司机在线位置为圆心做 {@code GEOSEARCH}，
     * 距离由近到远。
     * <p>
     * <b>三分支</b>：
     * <ol>
     *   <li>司机未上线 —— 没有圆心，返回空池，由前端引导"先上线"；</li>
     *   <li>Redis 不可用 / 地理池尚未建立 —— 退回按时间排序的 DB 查询。
     *       缓存是加速结构，绝不能因为它不可用就让司机看不到任何订单；</li>
     *   <li>正常 —— 走地理池，按距离排序。</li>
     * </ol>
     *
     * @param driverId 当前登录司机（由 controller 从登录态取出，不信任请求体）
     * @param page     页码，从 1 开始
     * @param size     页大小
     */
    @Override
    public PageResult<RideOrderVO> getDriverOrderPool(String driverId, Integer page, Integer size) {
        int p = page == null ? 1 : page;
        int s = size == null ? 10 : size;
        if (p <= 0 || s <= 0) {
            throw new IllegalArgumentException("page/size必须为正数");
        }
        if (driverId == null || driverId.isBlank()) {
            throw new IllegalArgumentException("driverId不能为空");
        }

        DriverGeoIndex.OnlineStatus onlineStatus = driverGeoIndex.status(driverId);
        if (onlineStatus == DriverGeoIndex.OnlineStatus.OFFLINE) {
            return emptyPool(p, s);
        }

        Optional<Point> origin = onlineStatus == DriverGeoIndex.OnlineStatus.ONLINE
                ? driverGeoIndex.position(driverId)
                : Optional.empty();
        if (origin.isEmpty()) {
            // 心跳在但坐标丢了，或 Redis 异常 —— 一律降级，不把司机挡在门外
            log.warn("司机在线但取不到坐标，工单池降级为时间排序: driverId={}, status={}", driverId, onlineStatus);
            return legacyTimeSortedPool(p, s);
        }

        Optional<List<OrderGeoPool.GeoOrder>> candidates = orderGeoPool
                .search(origin.get().getLng(), origin.get().getLat());
        if (candidates.isEmpty()) {
            return legacyTimeSortedPool(p, s);
        }

        return buildDistanceSortedPool(candidates.get(), p, s);
    }

    /**
     * 由地理池的候选集装配分页结果
     * <p>
     * 池里的候选必须<b>回表校验</b>：订单被接单/取消到摘除之间存在时间差，
     * 池里可能残留已经失效的订单。校验同时保证了"司机不会看到已经被人接走的单"。
     * <p>
     * 由于分页发生在过滤之后，这里一次性取回候选再在内存中切片 —— 候选量由
     * 地理池的扫描上限约束，不存在无界内存问题。
     */
    private PageResult<RideOrderVO> buildDistanceSortedPool(List<OrderGeoPool.GeoOrder> candidates, int p, int s) {
        if (candidates.isEmpty()) {
            return emptyPool(p, s);
        }

        List<Long> orderIds = new ArrayList<>(candidates.size());
        Map<Long, Double> distanceById = new HashMap<>(candidates.size());
        for (OrderGeoPool.GeoOrder candidate : candidates) {
            orderIds.add(candidate.orderId());
            distanceById.put(candidate.orderId(), candidate.distanceKm());
        }

        List<RideOrder> alive = rideOrderMapper.selectList(new LambdaQueryWrapper<RideOrder>()
                .eq(RideOrder::getIsDeleted, 0)
                .eq(RideOrder::getOrderStatus, RideOrderStatus.CREATED.getCode())
                .in(RideOrder::getOrderId, orderIds));

        Map<Long, RideOrder> orderById = new HashMap<>(alive.size());
        for (RideOrder order : alive) {
            orderById.put(order.getOrderId(), order);
        }

        // in() 查询不保证返回顺序，必须按地理池给出的距离序重排
        List<RideOrderVO> ordered = new ArrayList<>(alive.size());
        for (Long orderId : orderIds) {
            RideOrder order = orderById.get(orderId);
            if (order == null) {
                continue;
            }
            RideOrderVO vo = toVO(order);
            vo.setDistanceKm(BigDecimal.valueOf(distanceById.get(orderId))
                    .setScale(2, RoundingMode.HALF_UP));
            ordered.add(vo);
        }

        int from = Math.min((p - 1) * s, ordered.size());
        int to = Math.min(from + s, ordered.size());
        return PageResult.<RideOrderVO>builder()
                .page(p)
                .size(s)
                .total((long) ordered.size())
                .records(new ArrayList<>(ordered.subList(from, to)))
                .build();
    }

    /**
     * 降级路径：按创建时间倒序直查 DB
     * <p>
     * 这是地理池上线前的原逻辑，保留为 Redis 不可用时的兜底。
     */
    private PageResult<RideOrderVO> legacyTimeSortedPool(int p, int s) {
        int offset = (p - 1) * s;
        LambdaQueryWrapper<RideOrder> baseQw = new LambdaQueryWrapper<RideOrder>()
                .eq(RideOrder::getIsDeleted, 0)
                .eq(RideOrder::getOrderStatus, RideOrderStatus.CREATED.getCode());

        Long total = rideOrderMapper.selectCount(baseQw);
        List<RideOrder> list = rideOrderMapper.selectList(baseQw
                .orderByDesc(RideOrder::getCreateTime)
                .last("limit " + offset + "," + s));

        List<RideOrderVO> records = list.stream().map(this::toVO).toList();
        return PageResult.<RideOrderVO>builder()
                .page(p)
                .size(s)
                .total(total == null ? 0L : total)
                .records(records)
                .build();
    }

    /**
     * 空池（司机未上线 / 附近确实没有订单）
     */
    private PageResult<RideOrderVO> emptyPool(int p, int s) {
        return PageResult.<RideOrderVO>builder()
                .page(p)
                .size(s)
                .total(0L)
                .records(List.of())
                .build();
    }

    @Override
    public RideOrderVO getDriverCurrentOrder(String driverId) {
        if (driverId == null || driverId.isBlank()) {
            throw new IllegalArgumentException("driverId不能为空");
        }
        Long driverIdLong = convertToLong(driverId);
        RideOrder order = rideOrderMapper.selectOne(new LambdaQueryWrapper<RideOrder>()
                .eq(RideOrder::getDriverId, driverIdLong)
                .eq(RideOrder::getIsDeleted, 0)
                .notIn(RideOrder::getOrderStatus, List.of(
                        RideOrderStatus.FINISHED_WAIT_PAY.getCode(),
                        RideOrderStatus.PAID.getCode(),
                        RideOrderStatus.CANCELLED.getCode()))
                .orderByDesc(RideOrder::getUpdateTime)
                .last("limit 1"));
        if (order == null) {
            return null;
        }
        return toDetailVO(order, orderRouteService.getByTraceId(order.getMongoTraceId()));
    }

    private RideOrder getRequiredOrder(String orderId) {
        RideOrder order = rideOrderMapper.selectOne(
                new LambdaQueryWrapper<RideOrder>()
                        .eq(RideOrder::getOrderId, orderId)
                        .eq(RideOrder::getIsDeleted, 0));
        if (order == null) {
            throw new BusinessException(404, "订单不存在");
        }
        return order;
    }

    private RideOrderVO toDetailVO(RideOrder order, OrderRoute routeLine) {
        return RideOrderVO.builder()
                .orderId(order.getOrderId() != null ? order.getOrderId().toString() : null)
                .userId(order.getUserId() != null ? order.getUserId().toString() : null)
                .driverId(order.getDriverId() != null ? order.getDriverId().toString() : null)
                .estRoute(routeLine.getEstPolyline())
                .realRoute(routeLine.getRealPolyline() != null ? routeLine.getRealPolyline() : null)
                .vehicleType(order.getVehicleType())
                .isReservation(order.getIsReservation())
                .isExpedited(order.getIsExpedited())
                .safetyCode(order.getSafetyCode())
                .orderStatus(order.getOrderStatus())
                .cancelRole(order.getCancelRole())
                .cancelReason(order.getCancelReason())
                .createTime(order.getCreateTime())
                .scheduledTime(order.getScheduledTime())
                .driverAcceptTime(order.getDriverAcceptTime())
                .driverArriveTime(order.getDriverArriveTime())
                .pickupTime(order.getPickupTime())
                .finishTime(order.getFinishTime())
                .payTime(order.getPayTime())
                .startAddress(order.getStartAddress())
                .startLat(order.getStartLat())
                .startLng(order.getStartLng())
                .endAddress(order.getEndAddress())
                .endLat(order.getEndLat())
                .endLng(order.getEndLng())
                .estDistance(order.getEstDistance())
                .realDistance(order.getRealDistance())
                .estPrice(order.getEstPrice())
                .realPrice(order.getRealPrice())
                .priceBase(order.getPriceBase())
                .priceTime(order.getPriceTime())
                .priceDistance(order.getPriceDistance())
                .priceExpedited(order.getPriceExpedited())
                .priceRadio(order.getPriceRadio())
                .updateTime(order.getUpdateTime())
                .isDeleted(order.getIsDeleted())
                .build();
    }

    private RideOrderVO toVO(RideOrder order) {
        return RideOrderVO.builder()
                .orderId(order.getOrderId() != null ? order.getOrderId().toString() : null)
                .userId(order.getUserId() != null ? order.getUserId().toString() : null)
                .driverId(order.getDriverId() != null ? order.getDriverId().toString() : null)
                .vehicleType(order.getVehicleType())
                .isReservation(order.getIsReservation())
                .isExpedited(order.getIsExpedited())
                .safetyCode(order.getSafetyCode())
                .orderStatus(order.getOrderStatus())
                .cancelRole(order.getCancelRole())
                .cancelReason(order.getCancelReason())
                .createTime(order.getCreateTime())
                .scheduledTime(order.getScheduledTime())
                .driverAcceptTime(order.getDriverAcceptTime())
                .driverArriveTime(order.getDriverArriveTime())
                .pickupTime(order.getPickupTime())
                .finishTime(order.getFinishTime())
                .payTime(order.getPayTime())
                .startAddress(order.getStartAddress())
                .startLat(order.getStartLat())
                .startLng(order.getStartLng())
                .endAddress(order.getEndAddress())
                .endLat(order.getEndLat())
                .endLng(order.getEndLng())
                .estDistance(order.getEstDistance())
                .realDistance(order.getRealDistance())
                .estPrice(order.getEstPrice())
                .realPrice(order.getRealPrice())
                .priceBase(order.getPriceBase())
                .priceTime(order.getPriceTime())
                .priceDistance(order.getPriceDistance())
                .priceExpedited(order.getPriceExpedited())
                .priceRadio(order.getPriceRadio())
                .updateTime(order.getUpdateTime())
                .isDeleted(order.getIsDeleted())
                .build();
    }

    private PageResult<RideOrderVO> queryOrderPage(LambdaQueryWrapper<RideOrder> qw, int page, int size) {
        int offset = (page - 1) * size;
        Long total = rideOrderMapper.selectCount(qw);
        List<RideOrder> list = rideOrderMapper.selectList(qw
                .orderByDesc(RideOrder::getCreateTime)
                .last("limit " + offset + "," + size));

        List<RideOrderVO> records = list.stream().map(this::toVO).toList();
        return PageResult.<RideOrderVO>builder()
                .page(page)
                .size(size)
                .total(total == null ? 0L : total)
                .records(records)
                .build();
    }

    private String normalizeText(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String generateSafetyCode() {
        return String.format("%04d", ThreadLocalRandom.current().nextInt(0, 10000));
    }

    private BigDecimal getVehicleMultiplier(int vehicleTypeCode) {
        try {
            RideVehicleType type = RideVehicleType.fromCode(vehicleTypeCode);
            return switch (type) {
                case EXPRESS -> BigDecimal.ONE;
                case PREMIUM -> new BigDecimal("1.30");
                case LUXURY -> new BigDecimal("1.60");
            };
        } catch (Exception ignored) {
            return BigDecimal.ONE;
        }
    }

    private int estimateDurationMin(BigDecimal distanceKm) {
        // 简易估算：平均速度 35km/h
        double km = distanceKm == null ? 0.0 : distanceKm.doubleValue();
        double hours = km / 35.0;
        int minutes = (int) Math.ceil(hours * 60.0);
        return Math.max(minutes, 1);
    }

    private BigDecimal haversineKm(BigDecimal lat1, BigDecimal lng1, BigDecimal lat2, BigDecimal lng2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2.doubleValue() - lat1.doubleValue());
        double dLng = Math.toRadians(lng2.doubleValue() - lng1.doubleValue());
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1.doubleValue()))
                        * Math.cos(Math.toRadians(lat2.doubleValue()))
                        * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.asin(Math.min(1.0, Math.sqrt(a)));
        return BigDecimal.valueOf(r * c);
    }

    private BigDecimal calcPolylineDistanceKm(String realPolyline) {
        String normalized = normalizeText(realPolyline);
        if (normalized == null) {
            return null;
        }
        String[] points = normalized.split(";");
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal prevLat = null;
        BigDecimal prevLng = null;
        boolean hasSegment = false;
        for (String point : points) {
            if (point == null || point.isBlank()) {
                continue;
            }
            String[] parts = point.trim().split(",");
            if (parts.length != 2) {
                continue;
            }
            BigDecimal lng = parseCoordinate(parts[0]);
            BigDecimal lat = parseCoordinate(parts[1]);
            if (lng == null || lat == null) {
                continue;
            }
            if (prevLat != null && prevLng != null) {
                total = total.add(haversineKm(prevLat, prevLng, lat, lng));
                hasSegment = true;
            }
            prevLat = lat;
            prevLng = lng;
        }
        return hasSegment ? total.setScale(2, RoundingMode.HALF_UP) : null;
    }

    private BigDecimal parseCoordinate(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            return new BigDecimal(trimmed);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /**
     * 将雪花ID字符串转换为Long类型
     *
     * @param idStr 雪花ID字符串
     * @return 转换后的Long值
     * @throws IllegalArgumentException 如果ID格式无效
     */
    private Long convertToLong(String idStr) {
        if (idStr == null || idStr.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(idStr.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("无效的ID格式: " + idStr);
        }
    }

}
