/** 权威下单幂等存储：短事务领取准备租约、校验输入指纹并原子提交订单、稳定引用与发布待办。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.config.RideOrderTimeoutProperties;
import com.fancy.taxiagent.domain.dto.PreparedOrderCreation;
import com.fancy.taxiagent.exception.BusinessException;
import com.fancy.taxiagent.mapper.RideOrderMapper;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.time.ZoneId;
import java.util.*;

@Service
public class OrderCreationStore implements InitializingBean {
    private static final int PREPARE_LEASE_SECONDS = 300;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final RideOrderMapper orders;
    private final RideOrderTimeoutProperties timeouts;

    public OrderCreationStore(DataSource source, PlatformTransactionManager manager, RideOrderMapper orders,
            RideOrderTimeoutProperties timeouts) {
        this.jdbc = new JdbcTemplate(source);
        this.transactions = new TransactionTemplate(manager);
        this.orders = orders;
        this.timeouts = timeouts;
    }

    @Override public void afterPropertiesSet() {
        jdbc.queryForList("SELECT singleton_id,next_id FROM sys_ride_order_id_sequence LIMIT 0");
        jdbc.queryForList("SELECT user_id,creation_key,request_hash,owner_key,lease_until,order_id FROM sys_ride_order_creation LIMIT 0");
        jdbc.queryForList("SELECT order_id,accept_deadline_ms,owner_key,lease_until,delivered,attempts FROM sys_ride_order_creation_outbox LIMIT 0");
        jdbc.queryForList("SELECT order_id,deadline_ms,generation,owner_key,lease_until FROM sys_ride_order_timeout LIMIT 0");
    }

    /** 同键同参数已完成时立即返回；正在准备时明确拒绝重叠执行，过期准备只能由新所有者提交。 */
    public PreparedOrderCreation claim(String userId, String key, String fingerprint) {
        String owner = UUID.randomUUID().toString();
        return transactions.execute(tx -> {
            int inserted = jdbc.update("INSERT IGNORE INTO sys_ride_order_creation(user_id,creation_key,request_hash,owner_key,lease_until) "
                    + "VALUES(?,?,?,?,TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)))", userId, key, fingerprint, owner, PREPARE_LEASE_SECONDS);
            Map<String, Object> row = locked(userId, key);
            if (!fingerprint.equals(row.get("request_hash"))) throw new BusinessException(409, "该幂等键已用于不同下单参数，请使用新的键");
            Long id = row.get("order_id") == null ? null : ((Number) row.get("order_id")).longValue();
            if (id != null) return new PreparedOrderCreation(userId, key, fingerprint, null, id, null);
            if (inserted == 0) {
                if (Boolean.TRUE.equals(row.get("live")) || row.get("live") instanceof Number n && n.intValue() != 0)
                    throw new BusinessException(409, "该下单请求正在处理，请使用相同幂等键稍后重试");
                jdbc.update("UPDATE sys_ride_order_creation SET owner_key=?,lease_until=TIMESTAMPADD(SECOND,?,CURRENT_TIMESTAMP(6)) "
                        + "WHERE user_id=? AND creation_key=?", owner, PREPARE_LEASE_SECONDS, userId, key);
            }
            return new PreparedOrderCreation(userId, key, fingerprint, owner, null, null);
        });
    }

    /** 订单插入、幂等结果与发布待办共用事务；Agent 在外层同一事务中提交自己的任务结果。 */
    public String commit(PreparedOrderCreation prepared) {
        return transactions.execute(tx -> {
            Map<String, Object> row = locked(prepared.userId(), prepared.creationKey());
            if (!prepared.requestHash().equals(row.get("request_hash"))) throw new BusinessException(409, "下单输入与原幂等键不一致");
            if (row.get("order_id") != null) return row.get("order_id").toString();
            boolean live = Boolean.TRUE.equals(row.get("live")) || row.get("live") instanceof Number n && n.intValue() != 0;
            if (!live || !Objects.equals(prepared.owner(), row.get("owner_key"))) throw new BusinessException(409, "下单准备已失效，请使用相同幂等键重试");
            var order = Objects.requireNonNull(prepared.order(), "缺少经过校验的下单准备");
            if (!prepared.userId().equals(order.getUserId().toString()) || order.getOrderId() == null || order.getOrderId() <= 0)
                throw new IllegalArgumentException("下单准备与用户或订单身份不一致");
            if (orders.insert(order) != 1) throw new BusinessException(500, "订单创建未完整提交");
            jdbc.update("UPDATE sys_ride_order_creation SET order_id=?,owner_key=NULL,lease_until=NULL WHERE user_id=? AND creation_key=?",
                    order.getOrderId(), prepared.userId(), prepared.creationKey());
            long deadline = Math.addExact(order.getCreateTime().atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                    Math.multiplyExact(timeouts.getAcceptTimeoutMinutes(), 60_000L));
            jdbc.update("INSERT INTO sys_ride_order_creation_outbox(order_id,accept_deadline_ms) VALUES(?,?)", order.getOrderId(), deadline);
            jdbc.update(OrderDelayQueue.SCHEDULE_SQL, order.getOrderId(), deadline);
            return order.getOrderId().toString();
        });
    }

    /** 只释放明确在准备阶段失败的所有者，已提交或未知提交的请求不能被错误释放。 */
    public void preparationFailed(PreparedOrderCreation ticket) {
        jdbc.update("UPDATE sys_ride_order_creation SET owner_key=NULL,lease_until=NULL WHERE user_id=? AND creation_key=? "
                + "AND owner_key=? AND order_id IS NULL", ticket.userId(), ticket.creationKey(), ticket.owner());
    }

    public record Publication(long orderId, long acceptDeadlineMs, String owner) {}

    /** 有界工作线程按数据库租约领取发布待办，进程退出后其他实例可继续处理。 */
    public Optional<Publication> claimPublication() {
        return transactions.execute(tx -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT order_id,accept_deadline_ms FROM sys_ride_order_creation_outbox "
                    + "WHERE delivered=0 AND (lease_until IS NULL OR lease_until<=CURRENT_TIMESTAMP(6)) ORDER BY order_id LIMIT 1 FOR UPDATE SKIP LOCKED");
            if (rows.isEmpty()) return Optional.empty();
            long id = ((Number) rows.getFirst().get("order_id")).longValue();
            String owner = UUID.randomUUID().toString();
            jdbc.update("UPDATE sys_ride_order_creation_outbox SET owner_key=?,lease_until=TIMESTAMPADD(SECOND,30,CURRENT_TIMESTAMP(6)),"
                    + "attempts=attempts+1 WHERE order_id=?", owner, id);
            return Optional.of(new Publication(id, ((Number) rows.getFirst().get("accept_deadline_ms")).longValue(), owner));
        });
    }

    /** 发布完成只确认自己的租约，迟到工作不能确认新实例的投递。 */
    public void published(Publication publication) {
        jdbc.update("UPDATE sys_ride_order_creation_outbox SET delivered=1,owner_key=NULL,lease_until=NULL WHERE order_id=? AND owner_key=?",
                publication.orderId(), publication.owner());
    }

    private Map<String, Object> locked(String userId, String key) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT request_hash,owner_key,order_id,lease_until>CURRENT_TIMESTAMP(6) AS live "
                + "FROM sys_ride_order_creation WHERE user_id=? AND creation_key=? FOR UPDATE", userId, key);
        if (rows.size() != 1) throw new IllegalStateException("下单幂等身份缺失或不唯一");
        return rows.getFirst();
    }
}
