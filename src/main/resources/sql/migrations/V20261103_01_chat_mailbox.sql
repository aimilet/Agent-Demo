-- 会话邮箱迁移：短事务执行权、可靠请求及可重连事件；不会自动重放已经开始的工具调用。
CREATE TABLE sys_chat_mailbox (
    chat_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    active_request_id BIGINT NULL,
    owner_key VARCHAR(64) COLLATE utf8mb4_bin NULL,
    epoch BIGINT NOT NULL DEFAULT 0,
    lease_until DATETIME(6) NULL,
    critical_section TINYINT(1) NOT NULL DEFAULT 0,
    blocked TINYINT(1) NOT NULL DEFAULT 0,
    confirmation_id VARCHAR(64) COLLATE utf8mb4_bin NULL,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    KEY idx_mailbox_lease (blocked, lease_until),
    KEY idx_mailbox_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话执行权与确认版本';

CREATE TABLE sys_chat_mailbox_request (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    request_key VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
    chat_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL,
    user_id BIGINT NOT NULL,
    prompt MEDIUMTEXT NOT NULL,
    kind VARCHAR(16) NOT NULL,
    confirmation_id VARCHAR(64) COLLATE utf8mb4_bin NULL,
    feedback_consumed TINYINT(1) NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL,
    cancel_requested TINYINT(1) NOT NULL DEFAULT 0,
    failure VARCHAR(512) NULL,
    event_seq BIGINT NOT NULL DEFAULT 0,
    event_chars BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    started_at DATETIME(6) NULL,
    finished_at DATETIME(6) NULL,
    UNIQUE KEY uk_mailbox_request (request_key),
    KEY idx_mailbox_pending (chat_id,status,id),
    KEY idx_mailbox_expiry (status,created_at,id),
    KEY idx_mailbox_request_owner (user_id,request_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='按会话入队的可靠请求';

CREATE TABLE sys_chat_mailbox_event (
    request_id BIGINT NOT NULL,
    sequence_no BIGINT NOT NULL,
    event_json MEDIUMTEXT NOT NULL,
    PRIMARY KEY (request_id,sequence_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='请求事件日志及重连游标';
