/** 业务测试装配：真实订单、客服、占用与待办存储，仅替换 Redis、模型、路线和 JDBC 连接。 */
package com.fancy.taxiagent.business;

import com.fancy.taxiagent.agentbase.amap.service.*;
import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.domain.entity.RideOrder;
import com.fancy.taxiagent.domain.entity.Ticket;
import com.fancy.taxiagent.mapper.UserAuthMapper;
import com.fancy.taxiagent.security.UserToken;
import com.fancy.taxiagent.security.UserTokenContext;
import com.fancy.taxiagent.service.base.*;
import com.fancy.taxiagent.service.impl.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.redisson.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.data.redis.core.*;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

final class BusinessFixture {
    final BusinessTestDatabase db = new BusinessTestDatabase();
    final DriverOrderStore drivers = db.driverStore();
    final OrderDelayQueue queue = db.queue();
    final OrderGrabService grab = mock(OrderGrabService.class);
    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    final ValueOperations<String, String> values = mock(ValueOperations.class);
    final RLock orderLock = mock(RLock.class);
    final RedissonClient redisson = mock(RedissonClient.class);
    final RideOrderTimeoutProperties properties = new RideOrderTimeoutProperties();
    final TicketPoolIndex pool = new TicketPoolIndex(redis, db.ticketMapper, mock(RedisLock.class), db.revisionStore());
    final RideOrderServiceImpl orders;
    final TicketServiceImpl tickets;

    @SuppressWarnings("unchecked")
    BusinessFixture() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.increment(anyString())).thenAnswer(call -> ++number);
        when(grab.tryGrab(anyString(), anyString())).thenReturn(OrderGrabService.GrabResult.SUCCESS);
        when(redisson.getLock(anyString())).thenReturn(orderLock);
        try { when(orderLock.tryLock(anyLong(), eq(TimeUnit.SECONDS))).thenReturn(true); }
        catch (InterruptedException impossible) { throw new AssertionError(impossible); }
        orders = new RideOrderServiceImpl(db.orderMapper, mock(AmapRouteService.class), mock(OrderRouteService.class),
                mock(AmapGeoRegeoService.class), grab, queue, mock(OrderGeoPool.class), mock(DriverGeoIndex.class),
                properties, redisson, mock(OrderCreationStore.class), mock(OrderIdAllocator.class), new ObjectMapper(), drivers);
        var target = new TicketServiceImpl(db.ticketMapper, db.chatMapper, mock(UserAuthMapper.class), redis, new ObjectMapper(),
                mock(DelayedCacheEvictor.class), mock(RedisLock.class), pool, db.creationStore());
        ProxyFactory proxy = new ProxyFactory(target); proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(db.manager, new AnnotationTransactionAttributeSource()));
        tickets = (TicketServiceImpl) proxy.getProxy();
    }
    private long number;
    /** 数据只供测试，订单和工单真实状态由生产服务更新。 */
    void order(long id, int state, Long driver) {
        db.orders.put(id, RideOrder.builder().orderId(id).userId(1L).driverId(driver).orderStatus(state).isDeleted(0)
                .createTime(LocalDateTime.now().minusHours(2)).updateTime(LocalDateTime.now().minusHours(2))
                .driverAcceptTime(LocalDateTime.now().minusHours(2)).finishTime(LocalDateTime.now().minusHours(1))
                .startLng(new java.math.BigDecimal("116.4")).startLat(new java.math.BigDecimal("39.9")).build());
        if (driver != null && state < 50) db.drivers.put(driver, id);
    }
    void ticket(long id, int state, Long handler) {
        db.tickets.put(id, Ticket.builder().id(id).ticketId("T" + id).userId(1L).userType(1).ticketType(1).priority(1)
                .ticketStatus(state).handlerId(handler).title("费用问题").content("请核对账单")
                .createdAt(LocalDateTime.now()).updatedAt(LocalDateTime.now()).build());
        db.ticketSequence = Math.max(db.ticketSequence, id);
    }
    static void user(long id, String role) { UserTokenContext.set(UserToken.builder().userId(id).role(role).build()); }
}
