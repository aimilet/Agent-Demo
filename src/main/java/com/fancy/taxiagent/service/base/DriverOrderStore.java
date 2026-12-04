/** 司机占用权威存储：订单行、司机占用行和生命周期待办共用短事务，Redis 只提供预检加速。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;
import javax.sql.DataSource;
import java.util.*;
import java.util.function.Supplier;

@Service
@Slf4j
public class DriverOrderStore implements InitializingBean {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    /** JDBC 与订单 Mapper 共用数据源及事务管理器，关键写入参与同一本地事务。 */
    public DriverOrderStore(DataSource source, PlatformTransactionManager manager) {
        jdbc = new JdbcTemplate(source); transactions = new TransactionTemplate(manager);
    }
    /** 缺少占用表时拒绝启动，不能在没有数据库约束的情况下接受抢单。 */
    @Override public void afterPropertiesSet() {
        jdbc.queryForList("SELECT driver_id,order_id FROM sys_driver_order_slot LIMIT 0");
    }

    /** 每次只修改一笔订单，先锁订单行，再修改司机占用及待办，避免跨订单的锁顺序反转。 */
    public <T> T transaction(String orderId, Supplier<T> action) {
        long id = identity(orderId);
        return transactions.execute(status -> {
            List<Long> orders = jdbc.query("SELECT order_id FROM sys_ride_order WHERE order_id=? AND is_deleted=0 FOR UPDATE",
                    (row, index) -> row.getLong(1), id);
            if (orders.size() != 1) throw new BusinessException(404, "订单不存在");
            return action.get();
        });
    }

    /** 占用行的条件更新与接单更新在同一事务内执行，一名司机最多持有一个未结束订单。 */
    public void reserve(String driverId, String orderId) {
        requireTransaction();
        long driver = identity(driverId), order = identity(orderId);
        jdbc.update("INSERT IGNORE INTO sys_driver_order_slot(driver_id,order_id) VALUES(?,NULL)", driver);
        if (jdbc.update("UPDATE sys_driver_order_slot SET order_id=? WHERE driver_id=? AND order_id IS NULL", order, driver) != 1)
            throw new BusinessException(409, "司机已有未结束订单，无法接单");
    }

    /** 终态释放同样参与订单事务，只释放匹配的订单，迟到操作不能清除另一笔占用。 */
    public void release(String driverId, String expectedOrderId) {
        requireTransaction();
        jdbc.update("UPDATE sys_driver_order_slot SET order_id=NULL WHERE driver_id=? AND order_id=?",
                identity(driverId), identity(expectedOrderId));
    }

    /** 缓存冷读或结果核对只查询占用主键，不再对订单表进行热点计数查询。 */
    public String current(String driverId) {
        List<String> values = jdbc.query("SELECT order_id FROM sys_driver_order_slot WHERE driver_id=?",
                (row, index) -> row.getString(1), identity(driverId));
        return values.isEmpty() ? null : values.getFirst();
    }

    /** 缓存收尾在提交后执行，失败只记录受控信息，不能把已提交业务伪装为失败。 */
    public void afterCommit(Runnable action) {
        requireTransaction();
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                try { action.run(); }
                catch (RuntimeException failure) { log.warn("订单提交后缓存同步失败: type={}", failure.getClass().getSimpleName()); }
            }
        });
    }

    /** 拒绝脱离订单事务的占用写入或提交回调。 */
    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("司机占用和订单更新必须位于同一事务");
    }
    /** 所有订单及司机标识先做格式和范围校验，再作为 JDBC 参数绑定。 */
    private long identity(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("业务编号格式非法");
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("业务编号超过整数范围"); }
    }
}
