-- 复合请求计划、子运行和共享额度，与现有请求/执行代次同事务协调。
ALTER TABLE sys_chat_mailbox_request
    ADD plan_json MEDIUMTEXT NULL,
    ADD input_message_id BIGINT NULL,
    ADD model_calls INT NOT NULL DEFAULT 0,
    ADD tool_calls INT NOT NULL DEFAULT 0,
    ADD input_tokens BIGINT NOT NULL DEFAULT 0,
    ADD reserved_output_tokens BIGINT NOT NULL DEFAULT 0;

CREATE TABLE sys_chat_mailbox_task_run (
    request_id BIGINT NOT NULL,
    node_index INT NOT NULL,
    task_id VARCHAR(36) COLLATE utf8mb4_bin NOT NULL,
    intent VARCHAR(16) NOT NULL,
    history_revision BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'PLANNED',
    result_json MEDIUMTEXT NULL,
    PRIMARY KEY (request_id,node_index),
    UNIQUE KEY uk_request_task (request_id,task_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='复合请求的独立专家执行结果';
