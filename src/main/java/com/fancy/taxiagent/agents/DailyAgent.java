/*
 * 日常咨询 Agent：结合 MessageMemory 与天气、位置工具，通过 OpenAI 兼容客户端生成流式回复。
 */
package com.fancy.taxiagent.agents;

import com.fancy.taxiagent.agentbase.memory.MessageMemory;
import com.fancy.taxiagent.agentbase.memory.ContextBuilder;
import com.fancy.taxiagent.agentbase.memory.ContextLimitException;
import com.fancy.taxiagent.agentbase.memory.ToolCallCache;
import com.fancy.taxiagent.agentbase.tool.*;
import com.fancy.taxiagent.domain.dto.AgentEvent;
import com.fancy.taxiagent.domain.enums.POIInfoEnum;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Service;
import com.fancy.taxiagent.agentbase.execution.AgentRun;
import com.fancy.taxiagent.agentbase.task.TaskToolContext;
import com.fancy.taxiagent.agentbase.task.TaskToolPolicy;
import reactor.core.scheduler.Schedulers;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import java.math.BigDecimal;

import static com.fancy.taxiagent.config.ChatProperties.DAILY_AGENT_SYS_PROMPT;

@Service
@Slf4j
@RequiredArgsConstructor
public class DailyAgent {
    private final ChatModel openAiChatModel;
    private final MessageMemory messageMemory;
    private final ContextBuilder contextBuilder;
    private final ObjectMapper objectMapper;

    // 工具注入
    private final CurWeatherTool curWeatherTool;
    private final GeoRegeoTool geoRegeoTool;
    private final POISearchTool poiSearchTool;
    private final UserPOITool userPOITool;
    private final DailyTool dailyTool;
    private final ToolRepPointerTool toolRepPointerTool;
    private final POIAroundTool poiAroundTool;


    /**
     * 正常对话入口
     */
    public void invoke(AgentRun run, String chatId, String userId, String userMessage) {
        log.info("[DailyAgent] invoke: chatId={}, userId={}", chatId, userId);
        run.checkActive();
        contextBuilder.validateUserInput(userMessage);

        // 获取历史消息
        List<Message> history = new ArrayList<>(contextBuilder.loadHistory(run.task()));

        // 记录原始历史长度，用于后续只保存新增消息
        int originalHistorySize = history.size();

        // 添加用户消息
        if (!run.hasSharedInput()) {
            history.add(new UserMessage(userMessage));
            run.checkpoint(history, originalHistorySize, messageMemory);
        }

        // 启动工具执行循环
        runLoopStep(history, originalHistorySize, run, chatId, userId, contextBuilder.newToolCache());
    }

    /** 执行一轮流式生成，并将工具结果交回后续对话轮次。 */
    private void runLoopStep(List<Message> history, int originalHistorySize, AgentRun run, String chatId,
            String userId, ToolCallCache toolCache) {
        run.checkActive();
        if (run.yieldIfQueued()) return;
        List<ToolCallback> callbacks = TaskToolPolicy.callbacks(run.task(), List.of(ToolCallbacks.from(
            curWeatherTool, geoRegeoTool, poiSearchTool, userPOITool, dailyTool, toolRepPointerTool, poiAroundTool)));
        Consumer<String> toolListener = (msg) -> run.emit(AgentEvent.tool(msg));

        List<Message> modelHistory;
        try {
            modelHistory = contextBuilder.build(DAILY_AGENT_SYS_PROMPT, run.task(), run.assignment(), history, callbacks);
        } catch (ContextLimitException e) {
            run.checkpoint(history, originalHistorySize, messageMemory);
            AgentStreamSupport.fail(run, e);
            return;
        }
        Prompt prompt = new Prompt(modelHistory, OpenAiChatOptions.builder()
                .model(contextBuilder.model())
                .maxTokens(contextBuilder.responseReserveTokens())
                .streamUsage(true)
                .toolCallbacks(callbacks)
                .toolContext(TaskToolContext.data(run, userId, chatId, toolListener))
                .internalToolExecutionEnabled(false)
                .build());

        StringBuilder contentBuffer = new StringBuilder();
        AtomicReference<AssistantMessage> assistantMessageRef = new AtomicReference<>();

        run.reserveModel(contextBuilder.estimate(prompt), contextBuilder.responseReserveTokens());
        run.subscribe(this.openAiChatModel.stream(prompt).publishOn(Schedulers.boundedElastic()),
                        chatResponse -> {
                            contextBuilder.recordUsage(chatResponse, prompt);
                            Generation generation = chatResponse.getResult();
                            if (generation == null) {
                                return;
                            }
                            AssistantMessage msg = generation.getOutput();
                            String content = msg.getText();
                            if (content != null && !content.isEmpty()) {
                                run.emit(AgentEvent.message(content));
                                contentBuffer.append(content);
                            }
                            assistantMessageRef.set(msg);
                        },
                        () -> {
                            try {
                                AssistantMessage finalMsg = assistantMessageRef.get();
                                if (finalMsg == null) {
                                    // 保存新增的消息（从原始历史长度开始的子列表）
                                    run.checkpoint(history, originalHistorySize, messageMemory);
                                    run.complete();
                                    return;
                                }

                                AssistantMessage build = AssistantMessage.builder()
                                        .content(contentBuffer.toString())
                                        .properties(finalMsg.getMetadata())
                                        .toolCalls(finalMsg.getToolCalls())
                                        .build();
                                history.add(build);

                                List<AssistantMessage.ToolCall> toolCalls = finalMsg.getToolCalls();

                                if (!toolCalls.isEmpty()) {
                                    handleToolCalls(toolCalls, history, originalHistorySize, run, chatId, userId, toolCache);
                                } else {
                                    // 纯文本回复，保存新增的消息并结束
                                    run.checkpoint(history, originalHistorySize, messageMemory);
                                    run.complete();
                                }
                            } catch (RuntimeException e) {
                                AgentStreamSupport.fail(run, e);
                            }
                        });
    }

    /** 顺序处理并保存完整工具组，新输入出现后为未派发调用补齐明确的未执行结果。 */
    private void handleToolCalls(List<AssistantMessage.ToolCall> toolCalls, List<Message> history,
            int originalHistorySize, AgentRun run, String chatId, String userId, ToolCallCache toolCache) {
        run.critical(history, originalHistorySize, messageMemory, () -> {
            List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
            Consumer<String> listener = message -> run.emit(AgentEvent.tool(message));
            ToolContext toolContext = new ToolContext(TaskToolContext.data(run, userId, chatId, listener));
            for (AssistantMessage.ToolCall call : toolCalls) {
                // 新输入已经入队时不派发基于旧参数的工具，保留明确的未执行响应。
                ToolCallCache.Result result = !TaskToolPolicy.allowed(run.task(), call.name())
                        ? new ToolCallCache.Result("本任务未开放该工具，未执行。", null)
                        : run.hasQueuedInput()
                        ? new ToolCallCache.Result("本次未执行：收到新的用户消息，请基于最新信息重新选择工具。", null)
                        : run.tool(call, () -> toolCache.execute(call.name(), call.arguments(), call.id(),
                                () -> executeTool(call.name(), call.arguments(), toolContext)));
                toolRepPointerTool.recordCalling(call.id(), result.data(), toolContext);
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                        contextBuilder.toolResult(call.id(), call.name(), result)));
            }
            history.add(ToolResponseMessage.builder().responses(responses).build());
        });
        if (!run.yieldIfQueued()) runLoopStep(history, originalHistorySize, run, chatId, userId, toolCache);
    }



    /** 解析工具参数并调用现有业务工具，异常通过简短结果交还模型。 */
    private String executeTool(String toolName, String jsonArgs, ToolContext toolContext) {
        try {
            JsonNode rootNode = (jsonArgs == null || jsonArgs.isBlank())
                    ? objectMapper.createObjectNode()
                    : objectMapper.readTree(jsonArgs);

            switch (toolName) {
                // ====== CurWeatherTool ======
                case "getWeatherByLatLon" -> {
                    double lat = rootNode.get("lat").asDouble();
                    double lon = rootNode.get("lon").asDouble();
                    return curWeatherTool.getWeatherByLatLon(lat, lon, toolContext);
                }
                case "get3dayWeatherForecastByLatLon" -> {
                    double lat = rootNode.get("lat").asDouble();
                    double lon = rootNode.get("lon").asDouble();
                    return curWeatherTool.get3dayWeatherForecastByLatLon(lat, lon, toolContext);
                }
                case "getRain2hForecastByLatLon" -> {
                    double lat = rootNode.get("lat").asDouble();
                    double lon = rootNode.get("lon").asDouble();
                    return curWeatherTool.getRain2hForecastByLatLon(lat, lon, toolContext);
                }
                case "getWeatherAlertsByLatLon" -> {
                    double lat = rootNode.get("lat").asDouble();
                    double lon = rootNode.get("lon").asDouble();
                    return curWeatherTool.getWeatherAlertsByLatLon(lat, lon, toolContext);
                }
                case "getAirQualityByLatLon" -> {
                    double lat = rootNode.get("lat").asDouble();
                    double lon = rootNode.get("lon").asDouble();
                    return curWeatherTool.getAirQualityByLatLon(lat, lon, toolContext);
                }

                // ====== GeoRegeoTool ======
                case "regeo" -> {
                    double longitude = rootNode.get("longitude").asDouble();
                    double latitude = rootNode.get("latitude").asDouble();
                    return geoRegeoTool.regeo(longitude, latitude, toolContext);
                }
                case "geo" -> {
                    String address = rootNode.get("address").asText();
                    String city = rootNode.has("city") ? rootNode.get("city").asText() : "";
                    return geoRegeoTool.geo(address, city, toolContext);
                }

                // ====== POISearchTool ======
                case "searchPOIsByKeyword" -> {
                    String keyword = rootNode.has("keyword") ? rootNode.get("keyword").asText() : null;
                    String city = rootNode.has("city") ? rootNode.get("city").asText() : null;
                    return poiSearchTool.searchPOIsByKeyword(keyword, city, toolContext);
                }

                // ====== POIAroundTool ======
                case "searchAroundPOI" -> {
                    double longitude = rootNode.get("longitude").asDouble();
                    double latitude = rootNode.get("latitude").asDouble();
                    String keywords = rootNode.get("keywords").asText();
                    int radius = rootNode.get("radius").asInt();
                    return poiAroundTool.searchAroundPOI(longitude, latitude, keywords, radius, toolContext);
                }

                // ====== UserPOISearchTool ======
                case "listUserPOIs" -> {
                    return userPOITool.listUserPOIs(toolContext);
                }
                case "getUserPOIDetailByTag" -> {
                    String poiTag = rootNode.get("poiTag").asText();
                    return userPOITool.getUserPOIDetailByTag(poiTag, toolContext);
                }
                case "searchUserPOIDetail" -> {
                    String poiName = rootNode.get("poiName").asText();
                    return userPOITool.searchUserPOIDetail(poiName, toolContext);
                }

                // ====== UserPOITool (write ops) ======
                case "createNewPOI" -> {
                    String poiTag = rootNode.has("poiTag") ? rootNode.get("poiTag").asText(null) : null;
                    String poiName = rootNode.has("poiName") ? rootNode.get("poiName").asText(null) : null;
                    String poiAddress = rootNode.has("poiAddress") ? rootNode.get("poiAddress").asText(null) : null;
                    BigDecimal longitude = rootNode.has("longitude") && !rootNode.get("longitude").isNull()
                            ? new BigDecimal(rootNode.get("longitude").asText())
                            : null;
                    BigDecimal latitude = rootNode.has("latitude") && !rootNode.get("latitude").isNull()
                            ? new BigDecimal(rootNode.get("latitude").asText())
                            : null;
                    return userPOITool.createNewPOI(poiTag, poiName, poiAddress, longitude, latitude, toolContext);
                }
                case "updateUserPOIInfo" -> {
                    String poiTag = rootNode.has("poiTag") ? rootNode.get("poiTag").asText(null) : null;
                    String infoEnumText = rootNode.has("infoEnum") ? rootNode.get("infoEnum").asText(null) : null;
                    String value = rootNode.has("value") ? rootNode.get("value").asText(null) : null;

                    POIInfoEnum infoEnum = null;
                    if (infoEnumText != null && !infoEnumText.isBlank()) {
                        infoEnum = POIInfoEnum.valueOf(infoEnumText.trim());
                    }
                    return userPOITool.updateUserPOIInfo(poiTag, infoEnum, value, toolContext);
                }
                case "deleteUserPOI" -> {
                    String poiTag = rootNode.has("poiTag") ? rootNode.get("poiTag").asText(null) : null;
                    return userPOITool.deleteUserPOI(poiTag, toolContext);
                }

                // ====== DailyTool ======
                case "estimateBufferTime" -> {
                    double startLng = rootNode.get("startLng").asDouble();
                    double startLat = rootNode.get("startLat").asDouble();
                    double endLng = rootNode.get("endLng").asDouble();
                    double endLat = rootNode.get("endLat").asDouble();
                    return dailyTool.estimateBufferTime(startLng, startLat, endLng, endLat, toolContext);
                }
                case "estimatePrice" -> {
                    double startLng = rootNode.get("startLng").asDouble();
                    double startLat = rootNode.get("startLat").asDouble();
                    double endLng = rootNode.get("endLng").asDouble();
                    double endLat = rootNode.get("endLat").asDouble();
                    return dailyTool.estimatePrice(startLng, startLat, endLng, endLat, toolContext);
                }

                // ====== ToolRepPointerTool ======
                case "getToolResponse" -> {
                    return toolRepPointerTool.recall(rootNode, toolContext);
                }

                default -> {
                    return "Unknown tool: " + toolName;
                }
            }
        } catch (Exception e) {
            log.warn("[DailyAgent] 工具执行失败: type={}", e.getClass().getSimpleName());
            return "工具执行失败，请检查参数或稍后重试。";
        }
    }
}


