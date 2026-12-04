-- 上下文预算迁移：仅对现有库执行一次；初始化新库使用 init.sql。执行前按部署流程备份。
-- 大输入和完整工具原文不能受 TEXT 的 64KiB 上限限制。
ALTER TABLE sys_messages MODIFY message_text MEDIUMTEXT NOT NULL;
ALTER TABLE sys_chat_tool_repsonse MODIFY response MEDIUMTEXT NOT NULL;
CREATE INDEX idx_tool_chat_call ON sys_chat_tool_repsonse (chat_id, call_id, id);
