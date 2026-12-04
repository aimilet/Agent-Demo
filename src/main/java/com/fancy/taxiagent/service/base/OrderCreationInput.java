/** 下单输入校验与指纹：有效业务参数决定幂等身份，服务器补充的路线或时间不改变原始请求指纹。 */
package com.fancy.taxiagent.service.base;

import com.fancy.taxiagent.domain.dto.CreateOrderDTO;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

public final class OrderCreationInput {
    private static final BigDecimal MONEY_MAX = new BigDecimal("99999999.99");
    private OrderCreationInput() {}

    /** 所有下单入口都必须给出稳定服务器命名空间，不能用临时调用 ID 或本地锁代替幂等键。 */
    public static void validate(CreateOrderDTO dto) {
        if (dto == null || dto.getCreationKey() == null || !dto.getCreationKey().matches("(api_|task_)[A-Za-z0-9_-]{1,64}")
                || dto.getUserId() == null || !dto.getUserId().matches("[1-9][0-9]{0,18}"))
            throw new IllegalArgumentException("下单需要有效用户和稳定幂等键");
        try { if (Long.parseLong(dto.getUserId()) <= 0) throw new NumberFormatException(); }
        catch (NumberFormatException invalid) { throw new IllegalArgumentException("用户身份超出范围"); }
        if (dto.getVehicleType() == null || dto.getIsExpedited() == null || dto.getIsReservation() == null
                || !Set.of(1, 2, 3).contains(dto.getVehicleType()) || !Set.of(0, 1).contains(dto.getIsExpedited())
                || !Set.of(0, 1).contains(dto.getIsReservation())) throw new IllegalArgumentException("下单车型或布尔参数非法");
        coordinate(dto.getStartLat(), 90); coordinate(dto.getEndLat(), 90);
        coordinate(dto.getStartLng(), 180); coordinate(dto.getEndLng(), 180);
        address(dto.getStartAddress()); address(dto.getEndAddress());
        if (dto.getIsReservation() == 1 && dto.getScheduledTime() == null) throw new IllegalArgumentException("预约单需要预约时间");
        if (dto.getScheduledTime() != null && (dto.getScheduledTime().getYear() < 1000 || dto.getScheduledTime().getYear() > 9999))
            throw new IllegalArgumentException("预约时间超出存储范围");
        if (dto.getMongoTraceId() != null && !dto.getMongoTraceId().matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("路线引用非法");
        number(dto.getEstPrice()); number(dto.getRadio());
        if (dto.getEstDistance() != null && (dto.getEstDistance().signum() < 0 || dto.getEstDistance().scale() > 12
                || dto.getEstDistance().compareTo(MONEY_MAX) > 0)) throw new IllegalArgumentException("下单预估里程非法");
    }

    private static void coordinate(BigDecimal value, int bound) {
        if (value == null || value.precision() > 20 || value.scale() > 12 || value.abs().compareTo(BigDecimal.valueOf(bound)) > 0)
            throw new IllegalArgumentException("下单经纬度非法");
    }
    private static void address(String value) {
        if (value != null && value.length() > 255) throw new IllegalArgumentException("下单地址超过存储长度");
    }
    private static void number(BigDecimal value) {
        if (value != null && (value.signum() < 0 || value.scale() > 2 || value.compareTo(MONEY_MAX) > 0))
            throw new IllegalArgumentException("下单价格、倍率或里程非法");
    }

    /** 固定字段和数字规范化，使 1.0/1.00 等价，业务参数改变则拒绝复用旧键。 */
    public static String fingerprint(CreateOrderDTO dto, ObjectMapper json) {
        Map<String, Object> fields = new TreeMap<>();
        fields.put("userId", dto.getUserId()); fields.put("vehicleType", dto.getVehicleType());
        fields.put("isReservation", dto.getIsReservation()); fields.put("isExpedited", dto.getIsExpedited());
        fields.put("scheduledTime", dto.getScheduledTime() == null ? null : dto.getScheduledTime().toString());
        fields.put("startAddress", text(dto.getStartAddress())); fields.put("endAddress", text(dto.getEndAddress()));
        fields.put("startLat", decimal(dto.getStartLat())); fields.put("startLng", decimal(dto.getStartLng()));
        fields.put("endLat", decimal(dto.getEndLat())); fields.put("endLng", decimal(dto.getEndLng()));
        fields.put("trace", text(dto.getMongoTraceId())); fields.put("price", decimal(dto.getEstPrice()));
        fields.put("distance", decimal(dto.getEstDistance())); fields.put("radio", decimal(dto.getRadio()));
        try {
            byte[] bytes = json.writeValueAsString(fields).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (JsonProcessingException | NoSuchAlgorithmException invalid) {
            throw new IllegalStateException("无法计算下单请求指纹", invalid);
        }
    }
    private static String decimal(BigDecimal value) { return value == null ? null : value.stripTrailingZeros().toPlainString(); }
    private static String text(String value) { return value == null || value.isBlank() ? null : value.trim(); }
}
