/** 工单创建幂等存储：稳定键行锁、实际工单和创建结果在同一短事务内提交，重试复用结果。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.exception.BusinessException;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import javax.sql.DataSource;
import java.util.*;
import java.util.function.Supplier;

@Service
public class TicketCreationStore implements InitializingBean {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    /** 幂等记录与工单 Mapper 使用同一业务事务，不引入跨存储提交。 */
    public TicketCreationStore(DataSource source, PlatformTransactionManager manager) {
        jdbc = new JdbcTemplate(source); transactions = new TransactionTemplate(manager);
    }
    /** 启动时检查必需表和字段，迁移缺失时不能接受非幂等工单创建。 */
    @Override public void afterPropertiesSet() {
        jdbc.queryForList("SELECT user_id,creation_key,request_hash,ticket_id FROM sys_ticket_creation LIMIT 0");
    }

    /** 两个实例同键提交只执行一次创建；外层事务失败时幂等结果也回滚。 */
    public String create(String userId, String key, String fingerprint, Supplier<String> creation) {
        long user = TicketCreationInput.positiveId(userId);
        if (key == null || !key.matches("[A-Za-z0-9_-]{1,96}") || fingerprint == null || !fingerprint.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("工单创建身份或参数指纹非法");
        return transactions.execute(status -> {
            jdbc.update("INSERT IGNORE INTO sys_ticket_creation(user_id,creation_key,request_hash) VALUES(?,?,?)", user, key, fingerprint);
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT request_hash,ticket_id FROM sys_ticket_creation WHERE user_id=? AND creation_key=? FOR UPDATE", user, key);
            if (rows.size() != 1) throw new IllegalStateException("工单创建身份缺失");
            if (!fingerprint.equals(rows.getFirst().get("request_hash"))) throw new BusinessException(409, "该幂等键已用于不同工单内容");
            Object result = rows.getFirst().get("ticket_id");
            if (result != null) return result.toString();
            String id = Objects.requireNonNull(creation.get(), "工单创建结果缺失");
            if (id.length() > 16 || id.isBlank()) throw new IllegalStateException("工单业务编号格式非法");
            if (jdbc.update("UPDATE sys_ticket_creation SET ticket_id=? WHERE user_id=? AND creation_key=?", id, user, key) != 1)
                throw new IllegalStateException("工单创建结果未完整保存");
            return id;
        });
    }
}
