/** 会话恢复结果：显示原始消息，并携带可恢复任务、报价版本及业务引用。 */
package com.fancy.taxiagent.domain.vo;

import com.fancy.taxiagent.agentbase.memory.SimpleMessage;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class RestoreChatVO {
    private String chatId;
    private List<SimpleMessage> messages;
    private List<java.util.Map<String, Object>> tasks;
}
