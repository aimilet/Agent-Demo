-- 下单幂等与发布待办：唯一业务键、准备租约和最终订单在同一 MySQL 数据源中协调。
CREATE TABLE sys_ride_order_id_sequence (
    singleton_id TINYINT NOT NULL PRIMARY KEY,
    next_id BIGINT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='多实例订单编号段分配';
INSERT INTO sys_ride_order_id_sequence(singleton_id,next_id)
    SELECT 1,COALESCE(MAX(order_id),0)+1 FROM sys_ride_order;

CREATE TABLE sys_ride_order_creation (
    user_id BIGINT NOT NULL,
    creation_key VARCHAR(80) COLLATE utf8mb4_bin NOT NULL,
    request_hash CHAR(64) COLLATE utf8mb4_bin NOT NULL,
    owner_key VARCHAR(36) COLLATE utf8mb4_bin NULL,
    lease_until DATETIME(6) NULL,
    order_id BIGINT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    PRIMARY KEY (user_id,creation_key),
    UNIQUE KEY uk_creation_order (order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='稳定下单身份与已提交订单引用';

CREATE TABLE sys_ride_order_creation_outbox (
    order_id BIGINT NOT NULL PRIMARY KEY,
    accept_deadline_ms BIGINT NOT NULL,
    owner_key VARCHAR(36) COLLATE utf8mb4_bin NULL,
    lease_until DATETIME(6) NULL,
    delivered TINYINT(1) NOT NULL DEFAULT 0,
    attempts INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    KEY idx_creation_delivery (delivered,lease_until,order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='创建提交后可恢复的缓存与队列发布';
