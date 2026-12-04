/** 完整工具结果归档：使用会话、任务与调用 ID 隔离缓存，参与确认事务时提交后才缓存原文。 */
package com.fancy.taxiagent.agentbase.memory;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fancy.taxiagent.constant.RedisKeyConstants;
import com.fancy.taxiagent.config.ChatContextProperties;
import com.fancy.taxiagent.domain.entity.ChatToolResponse;
import com.fancy.taxiagent.agentbase.task.ChatTaskStore;
import com.fancy.taxiagent.agentbase.task.TaskContext;
import com.fancy.taxiagent.mapper.ChatToolResponseMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.Map;
import java.util.LinkedHashMap;

@Component
public class ToolResponseMemory {

    private static final Duration DEFAULT_TOOL_CACHE_TTL = Duration.ofHours(24);

    private record CacheKey(String chatId, String taskId, String callId) {}
    private final Map<CacheKey, String> heapCache = new LinkedHashMap<>(16, 0.75f, true);
    private final ChatContextProperties properties;
    private long heapChars;
    private final StringRedisTemplate redisTemplate;
    private final ChatToolResponseMapper chatToolResponseMapper;
    private final ChatTaskStore tasks;

    public ToolResponseMemory(StringRedisTemplate redisTemplate, ChatToolResponseMapper chatToolResponseMapper,
            ChatContextProperties properties, ChatTaskStore tasks) {
        this.redisTemplate = redisTemplate;
        this.chatToolResponseMapper = chatToolResponseMapper;
        this.properties = properties;
        this.tasks = tasks;
    }

    /** 先归档工具原文，外层确认事务回滚时不向缓存发布尚未提交的反馈。 */
    public void save(String callId, TaskContext context, String response) {
        if (callId == null || callId.isBlank() || response == null) {
            return;
        }
        validateIds(callId, context);
        ChatToolResponse row = ChatToolResponse.builder()
                .callId(callId)
                .chatId(context.chatId())
                .taskId(context.taskId())
                .response(response)
                .build();
        chatToolResponseMapper.insert(row);
        cacheAfterCommit(callId, context, response);
    }

    /** 按当前任务读取工具原文；事务中的数据库读取也须等提交后才能回填共享缓存。 */
    public String get(String callId, TaskContext context) {
        if (callId == null || callId.isBlank()) {
            return null;
        }
        validateIds(callId, context);
        String inHeap = getHeap(new CacheKey(context.chatId(), context.taskId(), callId));
        if (inHeap != null) {
            return inHeap;
        }
        String key = RedisKeyConstants.toolResponseKey(context.chatId(), context.taskId(), callId);
        String inRedis = redisTemplate.opsForValue().get(key);
        if (inRedis != null) {
            putHeap(new CacheKey(context.chatId(), context.taskId(), callId), inRedis);
            redisTemplate.expire(key, DEFAULT_TOOL_CACHE_TTL);
            return inRedis;
        }
        ChatToolResponse row = chatToolResponseMapper.selectOne(
                new LambdaQueryWrapper<ChatToolResponse>()
                        .eq(ChatToolResponse::getCallId, callId)
                        .eq(ChatToolResponse::getChatId, context.chatId())
                        .eq(ChatToolResponse::getTaskId, context.taskId())
                        .orderByDesc(ChatToolResponse::getId)
                        .last("limit 1")
        );
        if (row == null) {
            return null;
        }
        cacheAfterCommit(callId, context, row.getResponse());
        return row.getResponse();
    }

    /** 与历史缓存相同，提交后发布；无外层事务时数据库语句已提交，可以立即缓存。 */
    private void cacheAfterCommit(String callId, TaskContext context, String data) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() { cache(callId, context, data); }
            });
        } else {
            cache(callId, context, data);
        }
    }

    /** 大结果只放持久化层；本地同时限制条目数、单条长度和总字符数。 */
    private void cache(String callId, TaskContext context, String data) {
        if (data == null || data.length() > properties.getToolCacheEntryMaxChars()) {
            return;
        }
        putHeap(new CacheKey(context.chatId(), context.taskId(), callId), data);
        redisTemplate.opsForValue().set(RedisKeyConstants.toolResponseKey(context.chatId(), context.taskId(), callId),
                data, DEFAULT_TOOL_CACHE_TTL);
    }

    private synchronized String getHeap(CacheKey key) {
        return heapCache.get(key);
    }

    private synchronized void putHeap(CacheKey key, String data) {
        if (data == null || data.length() > properties.getToolCacheEntryMaxChars()) {
            return;
        }
        String previous = heapCache.put(key, data);
        heapChars += data.length() - (previous == null ? 0 : previous.length());
        while (heapCache.size() > properties.getToolCacheEntries()
                || heapChars > properties.getToolCacheMaxChars()) {
            var iterator = heapCache.entrySet().iterator();
            var first = iterator.next();
            heapChars -= first.getValue().length();
            iterator.remove();
        }
    }

    private void validateIds(String callId, TaskContext context) {
        if (context == null || !callId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new IllegalArgumentException("工具调用或会话 ID 格式不符合存储约定");
        }
        tasks.requireBinding(context.userId(), context.chatId(), context.taskId(), context.historyRevision());
    }
}
