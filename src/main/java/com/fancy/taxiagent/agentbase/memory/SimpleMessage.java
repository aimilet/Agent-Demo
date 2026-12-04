/** 界面消息：保留显示角色、原文与任务标签，完整工具历史仍由任务视图读取。 */
package com.fancy.taxiagent.agentbase.memory;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import com.fancy.taxiagent.agentbase.task.TaskMessages;
import org.springframework.ai.chat.messages.Message;
import java.util.List;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class SimpleMessage {
    private String role;
    private String content;
    private String taskId;
    private String intent;
    private List<String> taskIds;

    /** 旧日志没有任务标签时只展示原文，不推断任务归属。 */
    public static SimpleMessage user(Message message){
        return from("USER", message);
    }

    public static SimpleMessage assistant(Message message){
        return from("ASSISTANT", message);
    }

    private static SimpleMessage from(String role, Message message) {
        Object task = message.getMetadata().get(TaskMessages.TASK_ID);
        Object intent = message.getMetadata().get(TaskMessages.INTENT);
        Object shared = message.getMetadata().get(TaskMessages.SHARED_TASKS);
        return new SimpleMessage(role, message.getText(), task instanceof String value ? value : null,
                intent instanceof String value ? value : null,
                shared instanceof List<?> ids ? ids.stream().filter(String.class::isInstance).map(String.class::cast).toList()
                        : task instanceof String value ? List.of(value) : List.of());
    }
}
