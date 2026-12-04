/** 可靠订单超时待办：截止时间、领取租约与代次存入 MySQL，改期和订单状态更新可以共同提交。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.exception.BusinessException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import javax.sql.DataSource;
import java.time.*;
import java.util.*;

@Component
public class OrderDelayQueue implements InitializingBean {
    /** 创建与状态流转共用同一条 SQL，订单事务回滚时待办也回滚。 */
    public static final String SCHEDULE_SQL = "INSERT INTO sys_ride_order_timeout(order_id,deadline_ms) VALUES(?,?) "
            + "ON DUPLICATE KEY UPDATE deadline_ms=VALUES(deadline_ms),generation=generation+1,owner_key=NULL,lease_until=NULL,attempts=0,failure=NULL";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final RideOrderTimeoutProperties properties;
    public record Claim(String orderId, long generation, String owner) {}

    /** 复用业务数据源；领取使用独立短事务，改期参与调用方订单事务。 */
    public OrderDelayQueue(DataSource source, PlatformTransactionManager manager, RideOrderTimeoutProperties properties) {
        jdbc = new JdbcTemplate(source); transactions = new TransactionTemplate(manager); this.properties = properties;
    }
    /** 缺少待办表或字段时拒绝启动，避免订单创建后没有可恢复的超时记录。 */
    @Override public void afterPropertiesSet() {
        jdbc.queryForList("SELECT order_id,deadline_ms,generation,owner_key,lease_until,attempts,failure FROM sys_ride_order_timeout LIMIT 0");
    }

    /** 按现有业务时长安排检查，输入溢出时明确失败，不产生过早或无限期待办。 */
    public void schedule(String orderId, Duration delay) {
        if (delay == null) throw new IllegalArgumentException("订单检查延迟不能为空");
        scheduleAtMillis(orderId, Math.addExact(System.currentTimeMillis(), Math.max(0, delay.toMillis())));
    }
    /** 直接使用订单状态的锚点时间计算截止，重试不能延长原业务期限。 */
    public void scheduleAt(String orderId, LocalDateTime deadline) {
        if (deadline == null) throw new IllegalArgumentException("订单检查截止时间不能为空");
        scheduleAtMillis(orderId, deadline.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli());
    }
    /** 创建或改期时保存新截止并撤销旧领取，旧工作器不能确认新代次。 */
    public void scheduleAtMillis(String orderId, long deadline) {
        if (deadline < 0) throw new IllegalArgumentException("订单检查截止时间非法");
        jdbc.update(SCHEDULE_SQL, identity(orderId), deadline);
    }

    /** 在订单终态事务内撤销检查；旧领取者的确认不能删除随后新建的任务。 */
    public void cancel(String orderId) {
        jdbc.update("DELETE FROM sys_ride_order_timeout WHERE order_id=?", identity(orderId));
    }

    /** 只领取不删除任务，多个实例通过 SKIP LOCKED 分摊；进程崩溃后租约到期可再次领取。 */
    public List<Claim> claimDue(int batchSize) {
        if (batchSize < 1 || batchSize > properties.getBatchSize()) throw new IllegalArgumentException("订单检查批次非法");
        return transactions.execute(status -> {
            List<Map<String, Object>> due = jdbc.queryForList("SELECT order_id,generation FROM sys_ride_order_timeout "
                    + "WHERE deadline_ms<=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6))*1000 AS SIGNED) "
                    + "AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(6)) ORDER BY deadline_ms,order_id LIMIT ? FOR UPDATE SKIP LOCKED", batchSize);
            List<Claim> claims = new ArrayList<>();
            for (var row : due) {
                long id = ((Number) row.get("order_id")).longValue();
                long generation = Math.addExact(((Number) row.get("generation")).longValue(), 1);
                String owner = UUID.randomUUID().toString();
                jdbc.update("UPDATE sys_ride_order_timeout SET generation=?,owner_key=?,lease_until=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)),attempts=attempts+1 WHERE order_id=?",
                        generation, owner, properties.getLeaseSeconds(), id);
                claims.add(new Claim(Long.toString(id), generation, owner));
            }
            return List.copyOf(claims);
        });
    }

    /** 订单行已加锁后再核对并锁住当前任务，失权工作不能推进订单状态。 */
    public void requireLive(Claim claim) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("超时执行权必须在订单事务内核对");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT generation,owner_key,lease_until>CURRENT_TIMESTAMP(6) AS live "
                + "FROM sys_ride_order_timeout WHERE order_id=? FOR UPDATE", identity(claim.orderId()));
        if (rows.size() != 1 || ((Number) rows.getFirst().get("generation")).longValue() != claim.generation()
                || !Objects.equals(rows.getFirst().get("owner_key"), claim.owner()) || !truth(rows.getFirst().get("live")))
            throw new BusinessException(409, "订单超时任务执行权已失效");
    }

    /** 只有成功处理的本代次可以确认，改期或新领取后旧 ACK 不产生影响。 */
    public void acknowledge(Claim claim) {
        jdbc.update("DELETE FROM sys_ride_order_timeout WHERE order_id=? AND generation=? AND owner_key=? AND lease_until>CURRENT_TIMESTAMP(6)",
                identity(claim.orderId()), claim.generation(), claim.owner());
    }
    /** 失败只延后本代次并释放自己的租约；保存失败时仍可由租约到期恢复。 */
    public void retry(Claim claim) {
        jdbc.update("UPDATE sys_ride_order_timeout SET deadline_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(6))*1000 AS SIGNED)+?,"
                + "owner_key=NULL,lease_until=NULL,failure=? WHERE order_id=? AND generation=? AND owner_key=?",
                properties.getRetryDelayMs(), "订单超时处理失败，等待重试", identity(claim.orderId()), claim.generation(), claim.owner());
    }
    private boolean truth(Object value) { return Boolean.TRUE.equals(value) || value instanceof Number number && number.intValue() != 0; }
    private long identity(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("订单编号格式非法");
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("订单编号超过整数范围"); }
    }
}
