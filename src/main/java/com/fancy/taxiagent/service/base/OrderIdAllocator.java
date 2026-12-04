/** 订单编号分配：MySQL 原子领取编号段，各实例本地使用独立区间，避免固定雪花节点的多实例冲突。 */
package com.fancy.taxiagent.service.base;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import javax.sql.DataSource;
import java.util.Objects;

@Component
public class OrderIdAllocator {
    private static final long BLOCK_SIZE = 1024;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private long next;
    private long end;

    public OrderIdAllocator(DataSource source, PlatformTransactionManager manager) {
        this.jdbc = new JdbcTemplate(source);
        this.transactions = new TransactionTemplate(manager);
    }

    /** 一次短事务分配 1024 个编号，外部准备失败只产生正常编号空隙，不复用已分配编号。 */
    public synchronized long nextId() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("订单编号必须在业务提交事务之外分配");
        if (next >= end) {
            Long start = transactions.execute(tx -> {
                Long current = jdbc.queryForObject("SELECT next_id FROM sys_ride_order_id_sequence WHERE singleton_id=1 FOR UPDATE", Long.class);
                long value = Objects.requireNonNull(current, "订单编号序列缺失");
                if (value <= 0) throw new IllegalStateException("订单编号序列非法");
                long exclusive = Math.addExact(value, BLOCK_SIZE);
                if (jdbc.update("UPDATE sys_ride_order_id_sequence SET next_id=? WHERE singleton_id=1", exclusive) != 1)
                    throw new IllegalStateException("订单编号段分配失败");
                return value;
            });
            next = Objects.requireNonNull(start);
            end = Math.addExact(next, BLOCK_SIZE);
        }
        return next++;
    }
}
