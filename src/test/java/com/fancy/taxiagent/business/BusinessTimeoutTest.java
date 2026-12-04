/** 可靠超时回归：生产领取、失权、改期、失败重试和业务状态更新，数据库连接为替身。 */
package com.fancy.taxiagent.business;

import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.exception.BusinessException;
import com.fancy.taxiagent.service.RideOrderService;
import com.fancy.taxiagent.service.base.OrderTimeoutJob;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class BusinessTimeoutTest {
    @Test void claimSurvivesCrashAndOldAcknowledgementCannotDeleteNewClaim() {
        var db = new BusinessTestDatabase(); var first = db.queue(); var second = db.queue();
        first.schedule("1001", Duration.ZERO);
        var old = first.claimDue(1).getFirst(); assertThat(second.claimDue(1)).isEmpty();
        db.due.get(1001L).put("lease", 0L);
        var current = second.claimDue(1).getFirst(); first.acknowledge(old); first.retry(old);
        assertThat(db.due.get(1001L).get("owner_key")).isEqualTo(current.owner());
        assertThatThrownBy(() -> db.transactions.execute(status -> { first.requireLive(old); return null; })).isInstanceOf(BusinessException.class);
        second.acknowledge(current); assertThat(db.due).isEmpty();
    }
    @Test void rescheduledTaskRejectsOldClaimAndFailedWorkRemainsQueued() {
        var db = new BusinessTestDatabase(); var queue = db.queue();
        queue.schedule("1001", Duration.ZERO); var old = queue.claimDue(1).getFirst();
        queue.schedule("1001", Duration.ofMinutes(5)); queue.acknowledge(old); queue.retry(old);
        assertThat(db.due).hasSize(1); assertThat(((Number) db.due.get(1001L).get("deadline_ms")).longValue()).isGreaterThan(System.currentTimeMillis());
        queue.schedule("1002", Duration.ZERO);
        RideOrderService orders = mock(RideOrderService.class); doThrow(new IllegalStateException("模拟存储失败")).when(orders).handleTimeoutOrder(any());
        new OrderTimeoutJob(queue, orders, new RideOrderTimeoutProperties()).pollTimeoutOrders();
        assertThat(db.due).containsKey(1002L); assertThat(db.due.get(1002L).get("owner_key")).isNull();
    }
    /** 真实状态机在当前领取内回池，后续新代次待办不能被旧确认删除。 */
    @Test void arrivalTimeoutReleasesDriverAndCreatesNewAcceptanceDeadline() {
        BusinessFixture f = new BusinessFixture(); f.order(1001, 20, 7L);
        f.queue.schedule("1001", Duration.ZERO); var claim = f.queue.claimDue(1).getFirst();
        f.orders.handleTimeoutOrder(claim); f.queue.acknowledge(claim);
        assertThat(f.db.orders.get(1001L).getOrderStatus()).isEqualTo(10);
        assertThat(f.db.orders.get(1001L).getDriverId()).isNull(); assertThat(f.db.drivers.get(7L)).isNull();
        assertThat(f.db.due).hasSize(1); assertThat(f.db.due.get(1001L).get("owner_key")).isNull();
    }
    @Test void timeoutStateAndRescheduleRollBackTogetherOnFailure() {
        BusinessFixture f = new BusinessFixture(); f.order(1001, 20, 7L);
        f.queue.schedule("1001", Duration.ZERO); var claim = f.queue.claimDue(1).getFirst(); f.db.failSql = "INSERT INTO sys_ride_order_timeout";
        assertThatThrownBy(() -> f.orders.handleTimeoutOrder(claim)).isInstanceOf(RuntimeException.class);
        assertThat(f.db.orders.get(1001L).getOrderStatus()).isEqualTo(20); assertThat(f.db.drivers.get(7L)).isEqualTo(1001L);
        assertThat(f.db.due.get(1001L).get("owner_key")).isEqualTo(claim.owner());
    }
}
