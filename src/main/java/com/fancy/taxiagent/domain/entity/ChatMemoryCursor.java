/** 后台提取游标：每会话增量处理权威日志，revision 保护并发提取和历史删除。 */
package com.fancy.taxiagent.domain.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.*;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sys_chat_memory_cursor")
public class ChatMemoryCursor {
    @TableId(value = "chat_id", type = IdType.INPUT)
    private String chatId;
    @TableField("user_id")
    private String userId;
    @TableField("processed_message_id")
    private Long processedMessageId;
    @TableField("pending_message_id")
    private Long pendingMessageId;
    private Long revision;
}
