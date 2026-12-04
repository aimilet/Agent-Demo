-- 会话摘要迁移：原始历史不删除，覆盖消息游标和版本号防止并发覆盖。
CREATE TABLE sys_chat_context_snapshot (
    chat_id CHAR(36) NOT NULL PRIMARY KEY,
    covered_message_id BIGINT NOT NULL DEFAULT 0,
    summary_json MEDIUMTEXT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话上下文摘要快照';
