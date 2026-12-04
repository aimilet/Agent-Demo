/** 对话提交参数：请求身份用于去重，确认身份绑定报价版本，严格拒绝 JSON 非字符串输入。 */
package com.fancy.taxiagent.domain.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@JsonIgnoreProperties(ignoreUnknown = true)
@Data
@AllArgsConstructor
@NoArgsConstructor
public class ChatParamDTO {
    private String prompt;
    private String requestId;
    private String confirmationId;
    private String taskId;
    private String intentHint;

    /** JSON 绑定不允许把数字、对象或数组隐式转换成用户文本或请求身份。 */
    @JsonCreator
    public static ChatParamDTO fromJson(@JsonProperty("prompt") JsonNode prompt,
            @JsonProperty("requestId") JsonNode requestId, @JsonProperty("confirmationId") JsonNode confirmationId,
            @JsonProperty("taskId") JsonNode taskId, @JsonProperty("intentHint") JsonNode intentHint) {
        return new ChatParamDTO(text(prompt), text(requestId), text(confirmationId), text(taskId), text(intentHint));
    }

    private static String text(JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException("对话参数必须是字符串");
        return value.textValue();
    }
}
