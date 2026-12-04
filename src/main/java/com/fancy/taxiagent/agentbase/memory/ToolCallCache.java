/** 单次用户请求的只读工具去重：规范化参数，写操作清空复用状态，绝不跨请求缓存执行。 */
package com.fancy.taxiagent.agentbase.memory;

import com.fancy.taxiagent.config.ChatContextProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

@Slf4j
public class ToolCallCache {
    /** 已逐一审查为查询用途；日常估价仅读取路线，订单准备、报价保存、确认和创建不在白名单内。 */
    private static final Set<String> READ_ONLY = Set.of(
            "geo", "regeo", "searchPOIsByKeyword", "searchAroundPOI",
            "getWeatherByLatLon", "get3dayWeatherForecastByLatLon", "getRain2hForecastByLatLon",
            "getWeatherAlertsByLatLon", "getAirQualityByLatLon", "getFlightInfo",
            "listUserPOIs", "getUserPOIDetailByTag", "searchUserPOIDetail", "searchKnowledgeBase",
            "searchOrderById", "searchOrdersByTime", "searchOrdersByCount", "getTaskFacts", "getToolResponse",
            "estimatePrice", "estimateBufferTime");
    public record Result(String data, String reusedFrom) {}
    private record Entry(String callId, String result, long createdAt) {}
    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private final ChatContextProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ToolCallCache(ChatContextProperties properties, ObjectMapper objectMapper, Clock clock) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /** 原始结果继续归档；缓存命中只省去真实执行，不省去工具协议响应。 */
    public Result execute(String name, String arguments, String callId, Supplier<String> execution) {
        if (arguments != null && arguments.length() > properties.getToolArgumentMaxChars()) {
            return new Result("工具参数超过长度限制", null);
        }
        boolean readOnly = isReadOnly(name);
        if (!readOnly) {
            entries.clear();
        }
        String key;
        try {
            JsonNode root = objectMapper.readTree(arguments == null || arguments.isBlank() ? "{}" : arguments);
            if (root == null || !root.isObject()) {
                return new Result("工具参数必须是 JSON 对象", null);
            }
            if (!readOnly) {
                return new Result(execution.get(), null);
            }
            key = name + ":" + objectMapper.writeValueAsString(canonical(root));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.warn("工具参数解析失败: cause={}", e.getClass().getSimpleName());
            return new Result("工具参数不是有效 JSON 对象", null);
        }
        Entry cached = entries.get(key);
        long now = clock.millis();
        if (cached != null && now >= cached.createdAt()
                && now - cached.createdAt() < properties.getReadToolReuseSeconds() * 1000L) {
            return new Result(cached.result(), cached.callId());
        }
        String result = execution.get();
        if (result != null && result.length() <= properties.getToolCacheEntryMaxChars()
                && !result.startsWith("工具执行失败") && !result.startsWith("Unknown tool")) {
            entries.put(key, new Entry(callId, result, now));
            while (entries.size() > properties.getReadToolReuseEntries()) {
                Iterator<String> iterator = entries.keySet().iterator();
                iterator.next();
                iterator.remove();
            }
        }
        return new Result(result, null);
    }

    public static boolean isReadOnly(String name) {
        return name != null && READ_ONLY.contains(name);
    }

    /** 递归排序对象键，数组保留顺序，避免仅因 JSON 字段顺序不同而重复执行。 */
    private Object canonical(JsonNode node) {
        if (node.isObject()) {
            Map<String, Object> sorted = new TreeMap<>();
            node.fields().forEachRemaining(field -> sorted.put(field.getKey(), canonical(field.getValue())));
            return sorted;
        }
        if (node.isArray()) {
            java.util.List<Object> items = new java.util.ArrayList<>();
            node.forEach(item -> items.add(canonical(item)));
            return items;
        }
        return node;
    }
}
