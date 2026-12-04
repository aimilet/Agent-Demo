/** 工单创建输入：业务内容由调用方提供，用户及稳定创建键由 Controller 或工具运行上下文注入。 */
package com.fancy.taxiagent.domain.dto;

import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;

/**
 * 创建工单请求DTO
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TicketCreateReqDTO {
    /** 同一请求的稳定键，HTTP 使用幂等头，Agent 使用服务端请求、任务与参数生成。 */
    private String creationKey;
    /**
     * 当前登录用户ID (Controller层注入)
     */
    private String userId;

    /**
     * 用户类型: 1-乘客, 2-司机
     */
    private Integer userType;

    /**
     * 关联订单ID (可选)
     */
    private Long orderId;

    /**
     * 工单类型: 1-物品遗失, 2-费用争议, 3-服务投诉, 4-安全问题, 5-其他
     */
    private Integer ticketType;

    /**
     * 优先级: 1-普通, 2-紧急, 3-特急
     */
    private Integer priority;

    /**
     * 工单标题
     */
    private String title;

    /**
     * 详细描述
     */
    private String content;
}
