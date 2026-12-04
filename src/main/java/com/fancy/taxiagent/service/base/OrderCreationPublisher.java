/** 创建发布工作器：事务提交后恢复状态缓存和地理索引，可靠超时任务已和订单共同保存在 MySQL。 */
package com.fancy.taxiagent.service.base;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.domain.enums.RideOrderStatus;
import com.fancy.taxiagent.mapper.RideOrderMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.concurrent.*;

@Component
@Slf4j
public class OrderCreationPublisher {
    /** 先检查类型，再用 NX 初始化状态，后续状态不能被迟到创建发布覆盖。 */
    private static final DefaultRedisScript<Long> PUBLISH = new DefaultRedisScript<>("""
            local statusType = redis.call('TYPE', KEYS[1]).ok
            local geoType = redis.call('TYPE', KEYS[2]).ok
            if (statusType ~= 'none' and statusType ~= 'string') or
               (geoType ~= 'none' and geoType ~= 'zset') then
                return redis.error_reply('creation publication key type mismatch')
            end
            redis.call('SET', KEYS[1], '10', 'EX', 7200, 'NX')
            if redis.call('GET', KEYS[1]) ~= '10' then return 0 end
            if tonumber(ARGV[3]) >= -85.05112878 and tonumber(ARGV[3]) <= 85.05112878 then
                redis.call('GEOADD', KEYS[2], ARGV[2], ARGV[3], ARGV[1])
                redis.call('EXPIRE', KEYS[2], 7200)
            end
            return 1
            """, Long.class);
    private final OrderCreationStore store;
    private final RideOrderMapper orders;
    private final StringRedisTemplate redis;
    private final RedissonClient redisson;
    private final Semaphore slots = new Semaphore(2);
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(work -> daemon(work, "order-creation-poll"));
    private final ExecutorService workers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(2), work -> daemon(work, "order-creation-publish"), new ThreadPoolExecutor.AbortPolicy());

    public OrderCreationPublisher(OrderCreationStore store, RideOrderMapper orders, StringRedisTemplate redis, RedissonClient redisson) {
        this.store = store; this.orders = orders; this.redis = redis; this.redisson = redisson;
    }

    /** 轮询只领取与投递，Redis 发布不阻塞其他定时任务或用户下单请求。 */
    @PostConstruct public void start() { poller.scheduleWithFixedDelay(this::tick, 1000, 1000, TimeUnit.MILLISECONDS); }

    public void tick() {
        for (int index = 0; index < 2 && slots.tryAcquire(); index++) {
            boolean submitted = false;
            try {
                var next = store.claimPublication();
                if (next.isEmpty()) return;
                workers.execute(() -> {
                    try { publish(next.get()); }
                    catch (RuntimeException failure) { log.warn("创建发布失败，待办由数据库租约恢复: type={}", failure.getClass().getSimpleName()); }
                    finally { slots.release(); }
                });
                submitted = true;
            } catch (RuntimeException failure) {
                log.warn("创建发布领取或入队失败: type={}", failure.getClass().getSimpleName());
            } finally {
                if (!submitted) slots.release();
            }
        }
    }

    /** 与业务状态流转共用订单锁；重投递读取最新状态，并由 Redis 原子操作阻止状态回退。 */
    public void publish(OrderCreationStore.Publication publication) {
        String id = Long.toString(publication.orderId());
        RLock lock = redisson.getLock(RedisKeyConstants.orderLockKey(id));
        boolean acquired;
        // 使用看门狗续租，发布 I/O 未返回时不因固定十秒租约到期让状态流转重叠。
        try { acquired = lock.tryLock(3, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException("创建发布被中断", interrupted); }
        if (!acquired) throw new IllegalStateException("订单状态正在流转");
        try {
            RideOrder order = orders.selectOne(new LambdaQueryWrapper<RideOrder>().eq(RideOrder::getOrderId, publication.orderId()));
            if (order != null && order.getIsDeleted() == 0 && order.getOrderStatus() == RideOrderStatus.CREATED.getCode()) {
                Long written = redis.execute(PUBLISH, List.of(RedisKeyConstants.orderStatusKey(id),
                        RedisKeyConstants.ORDER_GEO_POOL_KEY),
                        id, order.getStartLng().toPlainString(), order.getStartLat().toPlainString());
                if (written == null) throw new IllegalStateException("创建发布没有得到执行结果");
            }
            store.published(publication);
        } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
        }
    }

    @PreDestroy public void close() { poller.shutdownNow(); workers.shutdownNow(); }
    private static Thread daemon(Runnable work, String name) {
        Thread thread = new Thread(work, name); thread.setDaemon(true); return thread;
    }
}
