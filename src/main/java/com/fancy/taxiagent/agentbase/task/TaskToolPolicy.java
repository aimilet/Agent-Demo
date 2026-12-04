/** 专家能力策略：任务计划、模型 schema 与实际分发共同按意图和操作限制只读咨询及业务写入。 */
package com.fancy.taxiagent.agentbase.task;

import org.springframework.ai.tool.ToolCallback;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public final class TaskToolPolicy {
    private static final Set<String> WEATHER = Set.of("getWeatherByLatLon", "get3dayWeatherForecastByLatLon",
            "getRain2hForecastByLatLon", "getWeatherAlertsByLatLon", "getAirQualityByLatLon", "geo", "regeo",
            "searchPOIsByKeyword", "searchAroundPOI", "listUserPOIs", "getUserPOIDetailByTag", "searchUserPOIDetail", "getToolResponse");
    private static final Set<String> RULES = Set.of("searchKnowledgeBase", "getTaskFacts", "getToolResponse");
    private static final Set<String> ORDER_QUERY = Set.of("searchOrderById", "searchOrdersByTime", "searchOrdersByCount", "getTaskFacts", "getToolResponse");
    private static final Set<ChatIntent> QUERY_EXPERTS = Set.of(ChatIntent.WEATHER, ChatIntent.RULES, ChatIntent.ORDER_QUERY);
    private static final Set<String> DAILY_QUERY = Stream.concat(WEATHER.stream(),
            Stream.of("estimatePrice", "estimateBufferTime", "getFlightInfo")).collect(Collectors.toUnmodifiableSet());
    private TaskToolPolicy() {}

    /** 日常咨询只有 QUERY 可并行；保存或修改常用地点仍是业务写任务。 */
    public static boolean readOnly(ChatIntent intent, TaskAction action) {
        return QUERY_EXPERTS.contains(intent) || intent == ChatIntent.DAILY && action == TaskAction.QUERY;
    }

    /** 模型看到的 schema 与实际分发权限使用同一白名单。 */
    public static List<ToolCallback> callbacks(TaskContext task, List<ToolCallback> available) {
        return available.stream().filter(callback -> allowed(task, callback.getToolDefinition().name())).toList();
    }

    /** 未开放的调用仍须返回配对响应，但不能执行底层工具。 */
    public static boolean allowed(TaskContext task, String name) {
        if (task == null || name == null) return false;
        return switch (task.intent()) {
            case COORDINATOR -> false;
            case WEATHER -> WEATHER.contains(name);
            case RULES -> RULES.contains(name);
            case ORDER_QUERY -> ORDER_QUERY.contains(name);
            case DAILY -> task.action() != TaskAction.QUERY || DAILY_QUERY.contains(name);
            default -> true;
        };
    }
}
