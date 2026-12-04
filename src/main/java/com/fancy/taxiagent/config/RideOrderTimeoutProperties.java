/** 订单超时配置：限制可靠任务领取、重试和扫描预算，供 OrderDelayQueue 与 OrderTimeoutJob 使用。 */
package com.fancy.taxiagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.InitializingBean;

/**
 * 订单超时兜底配置
 * <p>
 * 三个场景的超时时长分别对应订单状态机里"卡住不动最久可以容忍多久"：
 * 创建后无人接单、接单后司机迟迟不到、行程结束后用户不付款。
 */
@Data
@Component
@ConfigurationProperties(prefix = "ride-order.timeout")
public class RideOrderTimeoutProperties implements InitializingBean {

    /**
     * 是否启用超时兜底
     * <p>
     * 关掉即退回"订单可以无限期停留在某个状态"的旧行为，便于对比与排障。
     */
    private boolean enabled = true;

    /**
     * 下单后无人接单的超时分钟数
     */
    private long acceptTimeoutMinutes = 15;

    /**
     * 司机接单后未到达乘客起点的超时分钟数
     */
    private long arriveTimeoutMinutes = 10;

    /**
     * 行程结束后未支付的超时分钟数
     */
    private long payTimeoutMinutes = 30;

    /**
     * 扫描间隔（毫秒）
     */
    private long pollIntervalMs = 5000L;

    /**
     * 单次扫描最多认领的任务数
     */
    private int batchSize = 100;

    /** 后台执行权由数据库租约确认，崩溃工作可在到期后由另一实例领取。 */
    private int leaseSeconds = 120;
    /** 单次失败只延后自己的任务，不阻塞整批或覆盖新代次。 */
    private int retryDelayMs = 5000;

    /** 调度和时间预算在启动时校验，拒绝负数、溢出和无界批次。 */
    @Override public void afterPropertiesSet() {
        if (acceptTimeoutMinutes < 1 || acceptTimeoutMinutes > 43200
                || arriveTimeoutMinutes < 1 || arriveTimeoutMinutes > 43200
                || payTimeoutMinutes < 1 || payTimeoutMinutes > 43200
                || pollIntervalMs < 100 || pollIntervalMs > 60000 || batchSize < 1 || batchSize > 1000
                || leaseSeconds < 30 || leaseSeconds > 600 || retryDelayMs < 1000 || retryDelayMs > 60000)
            throw new IllegalArgumentException("订单超时与任务执行预算配置非法");
    }
}
