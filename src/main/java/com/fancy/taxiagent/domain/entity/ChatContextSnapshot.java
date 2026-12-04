/** 会话上下文快照：摘要与原始 sys_messages 分开存储，游标和版本用于条件更新。 */
package com.fancy.taxiagent.domain.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.*;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sys_chat_context_snapshot")
public class ChatContextSnapshot {
    @TableId(value = "chat_id", type = IdType.INPUT)
    private String chatId;
    @TableField(exist = false)
    private String taskId;
    @TableField("covered_message_id")
    private Long coveredMessageId;
    @TableField("summary_json")
    private String summaryJson;
    private Long revision;
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
