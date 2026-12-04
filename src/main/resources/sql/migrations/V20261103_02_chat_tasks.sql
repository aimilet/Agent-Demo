-- 单会话多意图迁移：任务草稿、确认及历史视图独立保存，旧会话日志不推断为新的下单授权。
CREATE TABLE sys_chat_task (
    task_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL PRIMARY KEY,
    chat_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL,
    user_id BIGINT NOT NULL,
    intent VARCHAR(16) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    reference_task_id VARCHAR(36) COLLATE utf8mb4_bin NULL,
    open_order TINYINT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    draft_revision BIGINT NOT NULL DEFAULT 0,
    history_revision BIGINT NOT NULL DEFAULT 0,
    confirmation_id VARCHAR(64) COLLATE utf8mb4_bin NULL,
    pending_call_id VARCHAR(128) COLLATE utf8mb4_bin NULL,
    approved_revision BIGINT NULL,
    order_id VARCHAR(32) NULL,
    quarantined TINYINT(1) NOT NULL DEFAULT 0,
    state_json MEDIUMTEXT NOT NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_task_open_order (chat_id,open_order),
    UNIQUE KEY uk_task_confirmation (confirmation_id),
    KEY idx_task_chat (chat_id,intent,updated_at),
    KEY idx_task_owner (user_id,status,updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='逻辑任务与独立订单草稿';

CREATE TABLE sys_chat_task_message (
    task_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL,
    message_id BIGINT NOT NULL,
    PRIMARY KEY (task_id,message_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务与原始消息关联';

CREATE TABLE sys_chat_task_context_snapshot (
    task_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL PRIMARY KEY,
    chat_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL,
    covered_message_id BIGINT NOT NULL DEFAULT 0,
    summary_json MEDIUMTEXT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    KEY idx_task_snapshot_chat (chat_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='任务独立上下文摘要';

ALTER TABLE sys_chat_mailbox_request
    ADD task_hint_id VARCHAR(36) COLLATE utf8mb4_bin NULL,
    ADD intent_hint VARCHAR(32) NULL,
    ADD resolved_task_id VARCHAR(36) COLLATE utf8mb4_bin NULL,
    ADD resolved_intent VARCHAR(16) NULL,
    ADD task_history_revision BIGINT NULL;
ALTER TABLE sys_chat_mailbox DROP COLUMN confirmation_id;
ALTER TABLE sys_chat_tool_repsonse ADD task_id VARCHAR(36) COLLATE utf8mb4_bin NULL,
    ADD KEY idx_tool_task (task_id,call_id);
