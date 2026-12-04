/** 可靠超时任务工作器：领取保留待办，业务执行权在订单事务内核对，成功确认、失败延后重试。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.service.RideOrderService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 订单超时兜底轮询
 * <p>
 * 领取到期任务、交给业务处理、确认完成或延后失败任务。
 * <p>
 * <b>为什么不在循环里直接改库</b>：超时判定依赖对订单当前状态与时间戳的重读，
 * 这段逻辑属于订单状态机，放在 {@link RideOrderService#handleTimeoutOrder} 里
 * 才能与其它状态流转共用同一套口径。本类只负责"到点了叫醒它"。
 * <p>
 * 单条任务失败不影响整批，重试仍使用持久化待办，进程退出由数据库租约恢复。
 */
@Slf4j
@Component
public class OrderTimeoutJob {

    private final OrderDelayQueue orderDelayQueue;
    private final RideOrderService rideOrderService;
    private final RideOrderTimeoutProperties properties;

    public OrderTimeoutJob(OrderDelayQueue orderDelayQueue,
                           RideOrderService rideOrderService,
                           RideOrderTimeoutProperties properties) {
        this.orderDelayQueue = orderDelayQueue;
        this.rideOrderService = rideOrderService;
        this.properties = properties;
    }

    /**
     * 扫描到期订单
     * <p>
     * {@code fixedDelay} 而非 {@code fixedRate}：本轮处理完再开始计时，
     * 避免慢轮次把后续轮次挤成背靠背执行。
     */
    @Scheduled(fixedDelayString = "${ride-order.timeout.poll-interval-ms:5000}")
    public void pollTimeoutOrders() {
        if (!properties.isEnabled()) {
            return;
        }

        List<OrderDelayQueue.Claim> dueOrders;
        try {
            dueOrders = orderDelayQueue.claimDue(properties.getBatchSize());
        } catch (RuntimeException e) {
            log.warn("订单超时待办扫描失败: type={}", e.getClass().getSimpleName());
            return;
        }

        if (dueOrders.isEmpty()) {
            return;
        }
        log.debug("认领到 {} 条到期订单，开始处理", dueOrders.size());

        for (OrderDelayQueue.Claim claim : dueOrders) {
            try {
                rideOrderService.handleTimeoutOrder(claim);
                orderDelayQueue.acknowledge(claim);
            } catch (RuntimeException failure) {
                log.warn("订单超时处理失败: orderId={}, type={}", claim.orderId(), failure.getClass().getSimpleName());
                try {
                    if (failure instanceof com.fancy.taxiagent.exception.BusinessException business && business.getCode() == 404)
                        orderDelayQueue.acknowledge(claim);
                    else orderDelayQueue.retry(claim);
                }
                catch (RuntimeException retryFailure) { log.warn("订单超时重试未保存，由租约恢复: type={}", retryFailure.getClass().getSimpleName()); }
            }
        }
    }
}
