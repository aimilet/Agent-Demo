/** 用户偏好：结构化值、原文证据和删除标记独立于订单槽位，不表示创建订单授权。 */
package com.fancy.taxiagent.domain.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.*;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sys_user_preference")
public class UserPreference {
    @TableId(type = IdType.AUTO)
    private Long id;
    @TableField("user_id")
    private String userId;
    @TableField("preference_key")
    private String preferenceKey;
    @TableField("preference_value")
    private String preferenceValue;
    @TableField("source_chat_id")
    private String sourceChatId;
    @TableField("source_message_id")
    private Long sourceMessageId;
    @TableField("source_quote")
    private String sourceQuote;
    @TableField("is_deleted")
    private Boolean deleted;
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
