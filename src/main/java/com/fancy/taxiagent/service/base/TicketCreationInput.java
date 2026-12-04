/** 工单创建边界：规范化正文与类型，HTTP/Agent 使用服务端稳定身份，指纹绑定实际业务参数。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.domain.dto.TicketCreateReqDTO;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

public final class TicketCreationInput {
    private TicketCreationInput() {}

    /** 长度对齐工单表字段，优先级和发起人类型在进入事务之前校验。 */
    public static void normalize(TicketCreateReqDTO input) {
        if (input == null) throw new IllegalArgumentException("工单创建内容不能为空");
        positiveId(input.getUserId());
        if (input.getUserType() == null) input.setUserType(1);
        if (input.getPriority() == null) input.setPriority(1);
        if (input.getUserType() < 1 || input.getUserType() > 2 || input.getTicketType() == null
                || input.getTicketType() < 1 || input.getTicketType() > 5
                || input.getPriority() < 1 || input.getPriority() > 3 || input.getOrderId() != null && input.getOrderId() <= 0)
            throw new IllegalArgumentException("工单类型、优先级或关联订单格式非法");
        if (input.getPriority() > 1 && input.getTicketType() != 4)
            throw new IllegalArgumentException("只有安全问题允许设置高优先级");
        input.setTitle(text(input.getTitle(), 128, false));
        input.setContent(text(input.getContent(), 1536, true));
    }

    /** HTTP 必须提供显式重试身份，不能用随机值把重试变成第二笔创建。 */
    public static String apiKey(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,64}")) throw new IllegalArgumentException("缺少有效的工单幂等请求头");
        return "api_" + value;
    }
    /** 同请求、任务和业务参数生成同一工具身份；调用 ID 改变不会重复创建。 */
    public static String agentKey(TicketCreateReqDTO input, String requestId, String taskId, ObjectMapper json) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{1,64}") || taskId == null || taskId.length() > 64)
            throw new IllegalArgumentException("工单工具缺少服务端请求或任务身份");
        return "agent_" + digest((requestId + "\n" + taskId + "\n" + fingerprint(input, json)).getBytes(StandardCharsets.UTF_8));
    }
    /** 指纹只包含经过校验的业务内容；用户与稳定键由数据库复合主键隔离。 */
    public static String fingerprint(TicketCreateReqDTO input, ObjectMapper json) {
        normalize(input);
        Map<String, Object> data = new TreeMap<>();
        data.put("userType", input.getUserType()); data.put("orderId", input.getOrderId());
        data.put("type", input.getTicketType()); data.put("priority", input.getPriority());
        data.put("title", input.getTitle()); data.put("content", input.getContent());
        try { return digest(json.writeValueAsBytes(data)); }
        catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw new IllegalStateException("工单请求身份无法计算", invalid); }
    }
    public static long positiveId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("用户编号格式非法");
        try { return Long.parseLong(value); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("用户编号超过整数范围"); }
    }
    /** 标题拒绝控制字符，正文允许换行与制表符；非法 Unicode 不能进入 SQL 或工具结果。 */
    public static String text(String value, int limit, boolean multiline) {
        if (value == null || value.isBlank() || value.length() > limit || !StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || value.codePoints().anyMatch(point -> Character.isISOControl(point) && !(multiline && (point == '\n' || point == '\t'))))
            throw new IllegalArgumentException("工单文本为空、超过长度限制或格式非法");
        return value.trim();
    }
    private static String digest(byte[] value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value)); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 不可用", impossible); }
    }
}
