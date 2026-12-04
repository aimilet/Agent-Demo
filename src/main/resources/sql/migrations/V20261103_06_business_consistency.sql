-- 业务一致性修复：司机占用、可靠超时任务、工单创建幂等和完整索引版本。
-- 升级前先检查同一司机是否已有多笔进行中订单；占用唯一键会拒绝这类不一致数据。
CREATE TABLE sys_driver_order_slot (
    driver_id BIGINT NOT NULL PRIMARY KEY,
    order_id BIGINT NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_driver_slot_order (order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='司机当前未结束订单的权威占用';
INSERT INTO sys_driver_order_slot(driver_id,order_id)
SELECT driver_id,order_id FROM sys_ride_order
WHERE driver_id IS NOT NULL AND is_deleted=0 AND order_status IN (20,30,40);

CREATE TABLE sys_ride_order_timeout (
    order_id BIGINT NOT NULL PRIMARY KEY,
    deadline_ms BIGINT NOT NULL,
    generation BIGINT NOT NULL DEFAULT 1,
    owner_key CHAR(36) COLLATE utf8mb4_bin NULL,
    lease_until DATETIME(6) NULL,
    attempts BIGINT NOT NULL DEFAULT 0,
    failure VARCHAR(128) NULL,
    KEY idx_order_timeout_due (deadline_ms,lease_until,order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='可靠订单超时待办与执行代次';
-- 旧活跃订单先安排一次核对，工作器按现有锚点时间和实际配置重新计算截止时间。
INSERT INTO sys_ride_order_timeout(order_id,deadline_ms)
SELECT order_id,0 FROM sys_ride_order WHERE is_deleted=0 AND order_status IN (10,20,50);

CREATE TABLE sys_ticket_creation (
    user_id BIGINT NOT NULL,
    creation_key VARCHAR(96) COLLATE utf8mb4_bin NOT NULL,
    request_hash CHAR(64) COLLATE utf8mb4_bin NOT NULL,
    ticket_id VARCHAR(64) COLLATE utf8mb4_bin NULL,
    PRIMARY KEY (user_id,creation_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='同用户工单创建请求的幂等结果';

CREATE TABLE sys_ticket_pool_revision (
    status_code INT NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='工单池完整性和排序内容的权威版本';
INSERT INTO sys_ticket_pool_revision(status_code) VALUES(0),(1),(2),(3),(4);
ALTER TABLE sys_ticket ADD KEY idx_ticket_pool_sort (ticket_status,priority,updated_at,id);
