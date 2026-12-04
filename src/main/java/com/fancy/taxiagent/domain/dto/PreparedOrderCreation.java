/** 下单准备票据：保存稳定业务身份及租约，供服务和 Agent 在短事务中提交同一订单。 */
package com.fancy.taxiagent.domain.dto;

import com.fancy.taxiagent.domain.entity.RideOrder;

public record PreparedOrderCreation(String userId, String creationKey, String requestHash,
        String owner, Long existingOrderId, RideOrder order) {
    /** 已提交的相同请求直接复用订单号，不再执行地理编码或路线规划。 */
    public boolean committed() { return existingOrderId != null; }

    /** 业务准备与提交分开，外部 I/O 不放进任务或订单行锁事务。 */
    public PreparedOrderCreation prepared(RideOrder preparedOrder) {
        return new PreparedOrderCreation(userId, creationKey, requestHash, owner, existingOrderId, preparedOrder);
    }
}
