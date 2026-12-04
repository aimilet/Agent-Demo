/** 工具原文实体：归档会话与任务身份，使分页回查不能混入其他任务的结果。 */
package com.fancy.taxiagent.domain.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("sys_chat_tool_repsonse")
public class ChatToolResponse implements Serializable {

    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;

    @TableField("call_id")
    private String callId;

    @TableField("chat_id")
    private String chatId;
    @TableField("task_id")
    private String taskId;

    @TableField("response")
    private String response;
}
