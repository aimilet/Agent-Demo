/** 创建发布集成边界：只替换 Redis 与订单查询，验证投递失败保留待办以及已流转订单不回退缓存。 */
package com.fancy.taxiagent.tasks;

import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.mapper.RideOrderMapper;
import com.fancy.taxiagent.service.base.*;
import org.junit.jupiter.api.Test;
import org.redisson.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrderCreationPublisherTest {
    /** Redis 失败不能确认投递；重试交由数据库待办处理，不调用订单插入。 */
    @Test
    void redisFailureDoesNotMarkPublicationDelivered() throws Exception {
        Fixture f = new Fixture(10);
        when(f.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenThrow(new IllegalStateException("模拟 Redis 不可用"));
        try {
            assertThatThrownBy(() -> f.publisher.publish(f.publication)).isInstanceOf(IllegalStateException.class);
            verify(f.store, never()).published(any());
            verify(f.orders, never()).insert(any(RideOrder.class));
            verify(f.lock).unlock();
        } finally { f.publisher.close(); }
    }

    /** 已经接单或取消的订单只完成旧待办，不用旧创建状态重新初始化 Redis。 */
    @Test
    void advancedOrderStateDoesNotReinitializeCreatedCaches() throws Exception {
        for (int status : List.of(20, 90)) {
            Fixture f = new Fixture(status);
            try {
                f.publisher.publish(f.publication);
                verifyNoInteractions(f.redis);
                verify(f.store).published(f.publication);
                verify(f.orders, never()).insert(any(RideOrder.class));
            } finally { f.publisher.close(); }
        }
    }

    private static final class Fixture {
        final OrderCreationStore store = mock(OrderCreationStore.class);
        final RideOrderMapper orders = mock(RideOrderMapper.class);
        final StringRedisTemplate redis = mock(StringRedisTemplate.class);
        final RedissonClient redisson = mock(RedissonClient.class);
        final RLock lock = mock(RLock.class);
        final OrderCreationStore.Publication publication = new OrderCreationStore.Publication(1001, 1000000, "owner");
        final OrderCreationPublisher publisher = new OrderCreationPublisher(store, orders, redis, redisson);
        Fixture(int status) throws Exception {
            when(redisson.getLock(anyString())).thenReturn(lock);
            when(lock.tryLock(3, TimeUnit.SECONDS)).thenReturn(true);
            when(lock.isHeldByCurrentThread()).thenReturn(true);
            when(orders.selectOne(any())).thenReturn(RideOrder.builder().orderId(1001L).orderStatus(status).isDeleted(0)
                    .startLat(new java.math.BigDecimal("39.9")).startLng(new java.math.BigDecimal("116.4")).build());
        }
    }
}
