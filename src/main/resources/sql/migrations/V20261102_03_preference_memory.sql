-- 后台偏好迁移：值和来源独立于订单状态；删除使用墓碑防止旧任务复活偏好。
CREATE INDEX idx_chat_owner ON sys_chat (chat_id, user_id);
CREATE TABLE sys_user_preference (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    preference_key VARCHAR(32) NOT NULL,
    preference_value VARCHAR(64) NOT NULL,
    source_chat_id CHAR(36) NOT NULL,
    source_message_id BIGINT NOT NULL,
    source_quote VARCHAR(512) NOT NULL,
    is_deleted TINYINT(1) NOT NULL DEFAULT 0,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    UNIQUE KEY uk_user_preference (user_id, preference_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户明确偏好及来源';

CREATE TABLE sys_chat_memory_cursor (
    chat_id CHAR(36) NOT NULL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    processed_message_id BIGINT NOT NULL DEFAULT 0,
    pending_message_id BIGINT NOT NULL DEFAULT 0,
    revision BIGINT NOT NULL DEFAULT 0
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='后台偏好提取进度';
