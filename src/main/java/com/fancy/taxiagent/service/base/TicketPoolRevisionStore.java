/** 工单池权威版本：状态和排序内容变更与版本同事务提交，Redis 漏同步或过期结果不能伪装完整索引。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.domain.enums.TicketStatus;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import javax.sql.DataSource;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class TicketPoolRevisionStore implements InitializingBean {
    private final JdbcTemplate jdbc;
    public record Revision(int status, long previous, long next) {}
    /** 版本更新复用工单业务数据源及调用方事务。 */
    public TicketPoolRevisionStore(DataSource source) { jdbc = new JdbcTemplate(source); }
    /** 确认所有合法状态均已初始化版本，缺项时拒绝启动。 */
    @Override public void afterPropertiesSet() {
        Set<Integer> seeded = new HashSet<>(jdbc.queryForList("SELECT status_code FROM sys_ticket_pool_revision", Integer.class));
        if (!seeded.equals(Arrays.stream(TicketStatus.values()).map(TicketStatus::getCode).collect(Collectors.toSet())))
            throw new IllegalStateException("工单池版本迁移未完整执行");
    }

    /** 查询单个主键版本，不以 Redis 标记本身证明索引完整。 */
    public long current(int status) {
        TicketStatus.fromCode(status);
        return Objects.requireNonNull(jdbc.queryForObject("SELECT revision FROM sys_ticket_pool_revision WHERE status_code=?", Long.class, status));
    }
    /** 变更最多锁两个状态行，按状态编号顺序获取，避免状态互转时形成死锁。 */
    public List<Revision> changed(Collection<Integer> statuses) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("工单版本必须与工单变更同事务提交");
        List<Revision> revisions = new ArrayList<>();
        for (int status : new TreeSet<>(statuses)) {
            TicketStatus.fromCode(status);
            long before = Objects.requireNonNull(jdbc.queryForObject("SELECT revision FROM sys_ticket_pool_revision WHERE status_code=? FOR UPDATE", Long.class, status));
            long after = Math.addExact(before, 1);
            if (jdbc.update("UPDATE sys_ticket_pool_revision SET revision=? WHERE status_code=?", after, status) != 1)
                throw new IllegalStateException("工单池版本未完整保存");
            revisions.add(new Revision(status, before, after));
        }
        return List.copyOf(revisions);
    }
}
