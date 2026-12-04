/** 抢单 Redis 预检：Lua 只负责快速校验和临时司机位，DriverOrderStore 在数据库事务中裁决一司机一单。 */
package com.fancy.taxiagent.service.base;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.domain.enums.RideOrderStatus;
import com.fancy.taxiagent.mapper.RideOrderMapper;
import com.fancy.taxiagent.util.RedisScripts;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class OrderGrabService {
    static final String IDLE_SENTINEL = "__IDLE__";
    static final String MISSING_SENTINEL = "__MISSING__";
    private static final long ORDER_STATUS_TTL_SECONDS = 7200;
    private static final long MISSING_SENTINEL_TTL_SECONDS = 60;
    private static final long DRIVER_ACTIVE_TTL_SECONDS = 21600;
    private final StringRedisTemplate redis;
    private final RideOrderMapper orders;
    private final DriverOrderStore drivers;

    /** Redis 提供临时状态，订单 Mapper 与司机占用存储提供权威回源结果。 */
    public OrderGrabService(StringRedisTemplate redis, RideOrderMapper orders, DriverOrderStore drivers) {
        this.redis = redis; this.orders = orders; this.drivers = drivers;
    }
    public enum GrabResult { SUCCESS, ORDER_NOT_FOUND, ORDER_NOT_GRABBABLE, DRIVER_BUSY }

    /** 冷回填仅使用 NX，迟到的空闲查询不能覆盖其他请求已经写入的司机预占。 */
    public GrabResult tryGrab(String orderId, String driverId) {
        String statusKey = RedisKeyConstants.orderStatusKey(orderId);
        String status = redis.opsForValue().get(statusKey);
        if (status == null) {
            RideOrder order = orders.selectOne(new LambdaQueryWrapper<RideOrder>()
                    .select(RideOrder::getOrderStatus).eq(RideOrder::getOrderId, orderId).eq(RideOrder::getIsDeleted, 0));
            String value = order == null || order.getOrderStatus() == null ? MISSING_SENTINEL : order.getOrderStatus().toString();
            redis.opsForValue().setIfAbsent(statusKey, value,
                    MISSING_SENTINEL.equals(value) ? MISSING_SENTINEL_TTL_SECONDS : ORDER_STATUS_TTL_SECONDS, TimeUnit.SECONDS);
            status = redis.opsForValue().get(statusKey);
        }
        if (MISSING_SENTINEL.equals(status)) return GrabResult.ORDER_NOT_FOUND;
        String activeKey = RedisKeyConstants.driverActiveKey(driverId);
        if (redis.opsForValue().get(activeKey) == null) warmUpDriverActive(driverId, activeKey);
        Long result = precheck(orderId, activeKey);
        if (result != null && result == -2 && drivers.current(driverId) == null) {
            // 已提交释放的缓存回调可能失败：核对数据库空闲后清理匹配的旧预占。
            // 即使碰到尚未落库的预占，数据库占用行仍是最终约束，不能提交第二笔订单。
            String expected = redis.opsForValue().get(activeKey);
            if (expected != null) rollbackGrab(driverId, expected);
            else warmUpDriverActive(driverId, activeKey);
            result = precheck(orderId, activeKey);
        }
        if (result == null) {
            log.warn("抢单预检没有获得执行结果: orderId={}, driverId={}", orderId, driverId);
            return GrabResult.ORDER_NOT_GRABBABLE;
        }
        return switch (result.intValue()) {
            case 1 -> GrabResult.SUCCESS;
            case -2 -> GrabResult.DRIVER_BUSY;
            default -> GrabResult.ORDER_NOT_GRABBABLE;
        };
    }

    /** 一次脚本原子检查订单与司机状态并保存临时预占，成功仍需数据库裁决。 */
    private Long precheck(String orderId, String activeKey) {
        return redis.execute(RedisScripts.GRAB_ORDER_ATOMIC,
                List.of(RedisKeyConstants.orderStatusKey(orderId), activeKey),
                String.valueOf(RideOrderStatus.CREATED.getCode()), IDLE_SENTINEL, orderId, Long.toString(DRIVER_ACTIVE_TTL_SECONDS));
    }

    /** 比较和释放在同一个 Lua 内完成，不能用 GET 后 SET 清除另一笔新占用。 */
    public void rollbackGrab(String driverId, String expectedOrderId) {
        if (expectedOrderId == null) return;
        redis.execute(RedisScripts.SET_STRING_IF_MATCH, List.of(RedisKeyConstants.driverActiveKey(driverId)),
                expectedOrderId, IDLE_SENTINEL, Long.toString(DRIVER_ACTIVE_TTL_SECONDS));
    }

    /** 提交后或异常核对读取权威占用，只修正匹配的预占；未知提交不能被误判为空闲。 */
    public void reconcileOwnedGrab(String driverId, String expectedOrderId) {
        String active = drivers.current(driverId);
        redis.execute(RedisScripts.SET_STRING_IF_MATCH, List.of(RedisKeyConstants.driverActiveKey(driverId)),
                expectedOrderId, active == null ? IDLE_SENTINEL : active, Long.toString(DRIVER_ACTIVE_TTL_SECONDS));
    }
    /** 终态数据库释放完成后再同步缓存，迟到释放不会覆盖另一笔订单的预占。 */
    public void releaseDriver(String driverId, String expectedOrderId) { reconcileOwnedGrab(driverId, expectedOrderId); }

    /** 状态缓存只作为预检；调用方在数据库提交后、订单锁内同步。 */
    public void syncOrderStatus(String orderId, int status) {
        redis.opsForValue().set(RedisKeyConstants.orderStatusKey(orderId), Integer.toString(status), ORDER_STATUS_TTL_SECONDS, TimeUnit.SECONDS);
    }
    /** 订单锁内核对真实状态，修复预检失败或提交结果未知时的旧缓存。 */
    public void refreshOrderStatus(String orderId) {
        RideOrder order = orders.selectOne(new LambdaQueryWrapper<RideOrder>()
                .select(RideOrder::getOrderStatus).eq(RideOrder::getOrderId, orderId).eq(RideOrder::getIsDeleted, 0));
        if (order == null || order.getOrderStatus() == null)
            redis.opsForValue().set(RedisKeyConstants.orderStatusKey(orderId), MISSING_SENTINEL, MISSING_SENTINEL_TTL_SECONDS, TimeUnit.SECONDS);
        else syncOrderStatus(orderId, order.getOrderStatus());
    }

    /** 占用主键比订单表计数更便宜；NX 防止回源期间发生的新预占被覆盖。 */
    private void warmUpDriverActive(String driverId, String key) {
        String current = drivers.current(driverId);
        redis.opsForValue().setIfAbsent(key, current == null ? IDLE_SENTINEL : current, DRIVER_ACTIVE_TTL_SECONDS, TimeUnit.SECONDS);
    }
}
