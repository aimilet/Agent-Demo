/** 订单回归：同司机跨订单并发、占用与待办回滚、终态释放、支付和取消权限均使用生产业务代码。 */
package com.fancy.taxiagent.business;

import com.fancy.taxiagent.domain.enums.UserRole;
import com.fancy.taxiagent.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionSystemException;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BusinessOrderTest {
    /** 即使缓存误判两次可抢，数据库仍只提交一笔同司机订单。 */
    @Test void sameDriverCannotCommitTwoOrders() throws Exception {
        BusinessFixture f = new BusinessFixture(); f.order(1001, 10, null); f.order(1002, 10, null);
        ExecutorService workers = Executors.newFixedThreadPool(2); CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = new ArrayList<>();
            for (long id : List.of(1001L, 1002L)) futures.add(workers.submit(() -> {
                start.await();
                try { return f.orders.driverAcceptOrder(Long.toString(id), "7", null, null); }
                catch (BusinessException busy) { assertThat(busy.getCode()).isEqualTo(409); return false; }
            }));
            start.countDown(); int successes = 0;
            for (var future : futures) if (future.get(5, TimeUnit.SECONDS)) successes++;
            assertThat(successes).isEqualTo(1);
            assertThat(f.db.orders.values().stream().filter(order -> order.getOrderStatus() == 20).count()).isEqualTo(1);
            assertThat(f.db.drivers.get(7L)).isNotNull(); assertThat(f.db.due).hasSize(1);
        } finally { workers.shutdownNow(); }
    }
    /** 待办保存失败不能留下已接单记录或孤立司机占用。 */
    @Test void scheduleFailureRollsBackAcceptanceAndDriver() {
        BusinessFixture f = new BusinessFixture(); f.order(1001, 10, null);
        f.db.failSql = "INSERT INTO sys_ride_order_timeout";
        assertThatThrownBy(() -> f.orders.driverAcceptOrder("1001", "7", null, null)).isInstanceOf(RuntimeException.class);
        assertThat(f.db.orders.get(1001L).getOrderStatus()).isEqualTo(10);
        assertThat(f.db.drivers.get(7L)).isNull(); assertThat(f.db.due).isEmpty();
    }
    /** UNKNOWN 不自动释放权威占用，缓存回调及解锁失败不能覆盖已提交结果或原始事务异常。 */
    @Test void unknownCommitKeepsDatabaseOccupancyAndCacheFailureKeepsSuccess() {
        BusinessFixture unknown = new BusinessFixture(); unknown.order(1001, 10, null); unknown.db.unknownNextCommit = true;
        doThrow(new IllegalStateException("模拟解锁失联")).when(unknown.orderLock).unlock();
        assertThatThrownBy(() -> unknown.orders.driverAcceptOrder("1001", "7", null, null)).isInstanceOf(TransactionSystemException.class);
        assertThat(unknown.db.drivers.get(7L)).isEqualTo(1001L);
        BusinessFixture f = new BusinessFixture(); f.order(1001, 10, null);
        doThrow(new IllegalStateException("模拟缓存失联")).when(f.grab).syncOrderStatus(anyString(), anyInt());
        doThrow(new IllegalStateException("模拟解锁失联")).when(f.orderLock).unlock();
        assertThat(f.orders.driverAcceptOrder("1001", "7", null, null)).isTrue();
        assertThat(f.db.orders.get(1001L).getOrderStatus()).isEqualTo(20); assertThat(f.db.due).hasSize(1);
        verify(f.orderLock).unlock();
    }
    @Test void paymentAndCancellationRequireServerIdentity() {
        BusinessFixture f = new BusinessFixture(); f.order(1001, 50, 7L); f.order(1002, 20, 7L);
        assertThatThrownBy(() -> f.orders.payOrder("1001", "2", 1, "trade")).isInstanceOf(BusinessException.class);
        assertThat(f.db.orders.get(1001L).getOrderStatus()).isEqualTo(50);
        assertThatThrownBy(() -> f.orders.cancelOrder("1002", "2", UserRole.USER, "取消")).isInstanceOf(BusinessException.class);
        assertThat(f.orders.payOrder("1001", "1", 1, "trade")).isTrue();
        assertThat(f.orders.cancelOrder("1002", "1", UserRole.USER, "取消")).isNotNull();
        assertThat(f.db.orders.get(1002L).getOrderStatus()).isEqualTo(90); assertThat(f.db.drivers.get(7L)).isNull();
    }
    @Test void administratorCanCancelButBusyLockDoesNotReserveDriver() throws Exception {
        BusinessFixture f = new BusinessFixture(); f.order(1001, 20, 7L);
        assertThat(f.orders.cancelOrder("1001", "9", UserRole.ADMIN, "平台处理")).isNotNull();
        assertThat(f.db.orders.get(1001L).getCancelRole()).isEqualTo(3);
        BusinessFixture busy = new BusinessFixture(); busy.order(1002, 10, null);
        when(busy.orderLock.tryLock(0, TimeUnit.SECONDS)).thenReturn(false);
        assertThatThrownBy(() -> busy.orders.driverAcceptOrder("1002", "7", null, null)).isInstanceOf(BusinessException.class);
        verifyNoInteractions(busy.grab); assertThat(busy.db.drivers).isEmpty();
    }

    /** 行程结束、司机释放和未支付检查共同提交，下一笔订单不会被旧释放误清除。 */
    @Test void finishRideReleasesDatabaseSlotAndSchedulesPaymentCheck() {
        BusinessFixture f = new BusinessFixture(); f.order(1001, 40, 7L);
        var order = f.db.orders.get(1001L); order.setMongoTraceId("trace"); order.setPickupTime(java.time.LocalDateTime.now().minusMinutes(10));
        order.setVehicleType(1); order.setIsExpedited(0);
        assertThat(f.orders.finishRide("1001", "7", null, null, null, "116.4,39.9;116.41,39.91", null).getOrderId()).isEqualTo("1001");
        assertThat(f.db.drivers.get(7L)).isNull(); assertThat(f.db.orders.get(1001L).getOrderStatus()).isEqualTo(50);
        assertThat(f.db.due).containsKey(1001L);
        verify(f.grab).releaseDriver("7", "1001");
    }
}
