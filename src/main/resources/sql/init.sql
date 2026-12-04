-- TaxiAgent 业务表定义；由 compose.yaml 在全新 MySQL 数据卷中初始化 taxi_agent 数据库。
CREATE TABLE `sys_user` (
  `id` BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '自增主键',
  `user_id` BIGINT NOT NULL COMMENT '用户唯一标识(业务 雪花ID)',
  `username` VARCHAR(50) NOT NULL COMMENT '用户名',
  `email` VARCHAR(100) DEFAULT NULL COMMENT '用户邮箱',
  `password` VARCHAR(255) NOT NULL COMMENT '加密后的用户密码',
  `role` VARCHAR(20) COMMENT '用户权限/角色: ADMIN, USER, GUEST',
  `status` TINYINT(1) DEFAULT '1' COMMENT '账号状态: 0-禁用, 1-启用',
  `is_deleted` TINYINT(1) DEFAULT '0' COMMENT '逻辑删除: 0-未删除, 1-已删除',
  `last_login_time` DATETIME DEFAULT NULL COMMENT '最后登录时间',
  `create_time` DATETIME DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户登录表';

-- 兴趣点表
CREATE TABLE `sys_user_poi` (
                                `id` BIGINT AUTO_INCREMENT COMMENT '主键ID',
                                `user_id` BIGINT NOT NULL COMMENT '用户ID',
                                `poi_tag` VARCHAR(64) NOT NULL COMMENT '兴趣点标签',
                                `poi_name` VARCHAR(255) NOT NULL COMMENT '兴趣点名称',
                                `poi_address` VARCHAR(500) DEFAULT NULL COMMENT '兴趣点详细地址',
                                `longitude` DECIMAL(10, 7) NOT NULL COMMENT '经度',
                                `latitude` DECIMAL(10, 7) NOT NULL COMMENT '纬度',
                                PRIMARY KEY (`id`),
                                INDEX `idx_user_id` (`user_id`) -- 为用户ID建立索引，方便查询个人收藏
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci COMMENT='用户兴趣点表';

CREATE TABLE `sys_ride_order` (
    -- ================= 基础信息 =================
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '主键ID',
    `order_id` BIGINT NOT NULL COMMENT '订单ID',
    `user_id` BIGINT NOT NULL COMMENT '乘客用户ID',
    `driver_id` BIGINT DEFAULT NULL COMMENT '司机ID (接单后回填)',
    `mongo_trace_id` VARCHAR(64) DEFAULT NULL COMMENT '关联MongoDB的轨迹ID (路径规划结果)',

    -- ================= 订单核心参数 =================
    `vehicle_type` INT DEFAULT 1 COMMENT '车辆类型 (1:快车, 2:优享, 3:专车)',
    `is_reservation` TINYINT(1) DEFAULT 0 COMMENT '是否为预约单 (0:否, 1:是)',
    `is_expedited` TINYINT(1) DEFAULT 0 COMMENT '是否加急 (0:否, 1:是)',
    `safety_code` CHAR(4) DEFAULT NULL COMMENT '安全码 (乘客上车核销用)',

    -- ================= 状态流转 =================
    `order_status` TINYINT NOT NULL DEFAULT 10 COMMENT '状态: 10-创建, 20-司机接单, 30-司机到达, 40-行程中, 50-完成待支付, 60-已支付, 90-已取消',
    `cancel_role` TINYINT DEFAULT NULL COMMENT '取消方: 1-用户, 2-司机, 3-系统',
    `cancel_reason` VARCHAR(255) DEFAULT NULL COMMENT '取消原因',

    -- ================= 时间轴 =================
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '下单时间',
    `scheduled_time` DATETIME DEFAULT NULL COMMENT '预约上车时间 (仅预约单)',
    `driver_accept_time` DATETIME DEFAULT NULL COMMENT '司机接单时间',
    `driver_arrive_time` DATETIME DEFAULT NULL COMMENT '司机到达起点时间',
    `pickup_time` DATETIME DEFAULT NULL COMMENT '开始行程/上车时间 (计费开始)',
    `finish_time` DATETIME DEFAULT NULL COMMENT '结束行程/下车时间 (计费结束)',
    `pay_time` DATETIME DEFAULT NULL COMMENT '支付时间',

    -- ================= 位置信息 =================
    `start_address` VARCHAR(255) NOT NULL COMMENT '起点结构化地址文本',
    `start_lat` DECIMAL(10, 6) NOT NULL COMMENT '起点纬度',
    `start_lng` DECIMAL(10, 6) NOT NULL COMMENT '起点经度',
    `end_address` VARCHAR(255) NOT NULL COMMENT '终点结构化地址文本',
    `end_lat` DECIMAL(10, 6) NOT NULL COMMENT '终点纬度',
    `end_lng` DECIMAL(10, 6) NOT NULL COMMENT '终点经度',
    `est_distance` DECIMAL(10, 2) DEFAULT NULL COMMENT '预估距离(Km)',
    `real_distance` DECIMAL(10, 3) DEFAULT NULL COMMENT '实际距离(Km)',

    -- ================= 费用精细化 =================
    `est_price` DECIMAL(10, 2) DEFAULT NULL COMMENT '预估一口价',
    `real_price` DECIMAL(10, 2) DEFAULT NULL COMMENT '实际最终车费',
    `price_base` DECIMAL(10, 2) DEFAULT 0.00 COMMENT '基础里程费',
    `price_time` DECIMAL(10, 2) DEFAULT 0.00 COMMENT '时长费',
    `price_distance` DECIMAL(10, 2) DEFAULT 0.00 COMMENT '远途/空驶费',
    `price_expedited` DECIMAL(10, 2) DEFAULT 0.00 COMMENT '加急费',
    `price_radio` DECIMAL(10, 2) DEFAULT 0.00 COMMENT '乘算比例',

    -- ================= 系统字段 =================
    `update_time` DATETIME DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    `is_deleted` TINYINT(1) DEFAULT 0 COMMENT '逻辑删除',

    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_order_id` (`order_id`),
    KEY `idx_user_create_time` (`user_id`, `create_time`),
    KEY `idx_driver_create_time` (`driver_id`, `create_time`),
    KEY `idx_status_create_time` (`order_status`, `create_time`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='网约车订单表';

create table sys_messages
(
    `id`              bigint auto_increment not null primary key,
    `chat_id` char(36) not null,
    `message_text`    MEDIUMTEXT not null,
    `created_at`      DATETIME DEFAULT current_timestamp not null
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='对话历史表';
CREATE INDEX idx_chat_id_id_desc ON sys_messages (chat_id, id DESC);

CREATE TABLE `sys_chat_tool_repsonse`
(
    `id`              bigint auto_increment not null primary key,
    `call_id`         varchar(128) not null,
    `chat_id`         char(36) not null,
    `response`        MEDIUMTEXT not null,
    INDEX idx_tool_chat_call (chat_id, call_id, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='对话工具调用结果表';

create table `sys_chat`
(
    `id`              bigint auto_increment not null primary key,
    `chat_id`         char(36) not null,
    `user_id`         bigint not null,
    `title`           varchar(255) not null,
    `locked`          tinyint(1) DEFAULT 0 not null,
    `created_at`      DATETIME DEFAULT current_timestamp not null,
    `updated_at`      DATETIME DEFAULT current_timestamp not null
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 ;

-- 工单主表
CREATE TABLE `sys_ticket` (
                              `id` bigint NOT NULL AUTO_INCREMENT COMMENT '主键ID',
                              `ticket_id` varchar(16) NOT NULL COMMENT '工单对外编号(业务唯一标识)',
                              `user_id` bigint NOT NULL COMMENT '发起人ID',
                              `user_type` tinyint(4) NOT NULL DEFAULT 1 COMMENT '发起人类型: 1-乘客, 2-司机',
                              `order_id` bigint DEFAULT NULL COMMENT '关联的网约车订单ID',
    -- 核心状态与分类
                              `ticket_type` tinyint(4) NOT NULL COMMENT '工单类型: 1-物品遗失, 2-费用争议, 3-服务投诉, 4-安全问题, 5-其他',
                              `priority` tinyint(4) NOT NULL DEFAULT 1 COMMENT '优先级: 1-普通, 2-紧急, 3-特急',
                              `ticket_status` tinyint(4) NOT NULL DEFAULT 0 COMMENT '状态: 0-待分配, 1-处理中, 2-待用户确认, 3-已完成, 4-已关闭',
    -- 处理流程
                              `handler_id` bigint DEFAULT NULL COMMENT '当前处理客服ID',
    -- 内容信息
                              `title` varchar(128) NOT NULL COMMENT '工单标题',
                              `content` varchar(1536) NOT NULL COMMENT '工单详情描述',
    -- 结果反馈
                              `process_result` varchar(512) DEFAULT NULL COMMENT '处理结果摘要',
                              `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
                              `updated_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                              PRIMARY KEY (`id`),
                              UNIQUE KEY `uk_ticket_id` (`ticket_id`),
                              KEY `idx_user` (`user_id`, `user_type`),
                              KEY `idx_order_id` (`order_id`),
                              KEY `idx_handler_status` (`handler_id`, `ticket_status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='工单记录表';

-- 工单沟通记录表
CREATE TABLE `sys_ticket_chat` (
                                   `id` bigint NOT NULL AUTO_INCREMENT,
                                   `ticket_id` varchar(16) NOT NULL COMMENT '关联sys_ticket的ticket ID',
                                   `sender_id` bigint NOT NULL COMMENT '发送者ID',
                                   `sender_role` tinyint(4) NOT NULL COMMENT '发送者角色: 1-乘客, 2-司机, 3-客服, 0-系统自动',
                                   `content` varchar(1536) NOT NULL COMMENT '消息内容',
                                   `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
                                   PRIMARY KEY (`id`),
                                   KEY `idx_ticket_id` (`ticket_id`),
                                   KEY `idx_created_at` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='工单沟通记录表';

CREATE TABLE `sys_qa_info`
(
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY ,
    `group_id` BIGINT NOT NULL , -- 雪花 ID
    `answer` TEXT NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='rag问答对信息表';

CREATE TABLE `sys_qa_es`
(
    `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY ,
    `elastic_id` BIGINT NOT NULL , -- 雪花 ID
    `group_id` BIGINT NOT NULL , -- 雪花 ID
    `question` VARCHAR(255) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='rag问答对ES映射表';

-- 会话摘要迁移：原始历史不删除，覆盖消息游标和版本号防止并发覆盖。
CREATE TABLE sys_chat_context_snapshot (
    chat_id CHAR(36) NOT NULL PRIMARY KEY,
    covered_message_id BIGINT NOT NULL DEFAULT 0,
    summary_json MEDIUMTEXT NOT NULL,
    revision BIGINT NOT NULL DEFAULT 0,
    updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='会话上下文摘要快照';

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

-- 原文 RAG：原文件与可靠构建任务共用 MySQL，READY 代次控制 ES 片段可见性。
CREATE TABLE sys_rag_document (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    document_id CHAR(36) COLLATE utf8mb4_bin NOT NULL,
    upload_key CHAR(64) COLLATE utf8mb4_bin NOT NULL,
    file_name VARCHAR(128) NOT NULL,
    title VARCHAR(128) NOT NULL,
    source_data MEDIUMBLOB NOT NULL,
    content_hash CHAR(64) COLLATE utf8mb4_bin NOT NULL,
    size_bytes BIGINT NOT NULL,
    text_chars INT NOT NULL,
    line_count INT NOT NULL,
    uploader_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    generation BIGINT NOT NULL DEFAULT 0,
    chunk_count INT NOT NULL DEFAULT 0,
    owner_key CHAR(36) COLLATE utf8mb4_bin NULL,
    lease_until DATETIME(6) NULL,
    failure VARCHAR(256) NULL,
    created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
    UNIQUE KEY uk_rag_document (document_id),
    UNIQUE KEY uk_rag_upload (upload_key),
    KEY idx_rag_work (status,lease_until,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='知识库原文和构建发布代次';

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
