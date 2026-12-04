/** 上下文配置：统一各 Agent 的输入、输出、工具表示及本地缓存预算。 */
package com.fancy.taxiagent.config;

import lombok.Data;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "chat.context")
public class ChatContextProperties implements InitializingBean {
    private String model = "qwen3.8-flash";
    private int contextWindowTokens = 131072;
    private int maxInputTokens = 98304;
    private int responseReserveTokens = 4096;
    private int compressionTriggerTokens = 81920;
    private int compressionTargetTokens = 49152;
    private int summaryMaxTokens = 2048;
    private int summaryBatchTokens = 16384;
    private int historyReadPageSize = 256;
    private int memoryModelTimeoutSeconds = 45;
    private int recentTurns = 4;
    private double tokenSafetyFactor = 1.25;
    private int toolResultMaxTokens = 1024;
    private int toolRecallPageChars = 1600;
    private int toolArgumentMaxChars = 32768;
    private int userMessageMaxChars = 131072;
    private int readToolReuseSeconds = 30;
    private int readToolReuseEntries = 64;
    private int heapMaxChats = 256;
    private int heapMaxChars = 8_000_000;
    private int historyCacheMessages = 1000;
    private int toolCacheEntries = 256;
    private int toolCacheMaxChars = 4_000_000;
    private int toolCacheEntryMaxChars = 64000;

    /** 启动时检查预算关系，避免配置导致摘要请求或业务请求越过模型窗口。 */
    @Override
    public void afterPropertiesSet() {
        if (model == null || model.isBlank() || model.length() > 128
                || contextWindowTokens < 1024 || responseReserveTokens < 256
                || (long) maxInputTokens + responseReserveTokens > contextWindowTokens
                || compressionTargetTokens <= 0 || compressionTargetTokens >= compressionTriggerTokens
                || compressionTriggerTokens > maxInputTokens
                || summaryMaxTokens < 256 || summaryMaxTokens >= compressionTargetTokens
                || summaryBatchTokens <= summaryMaxTokens || summaryBatchTokens > maxInputTokens
                || (long) summaryBatchTokens + summaryMaxTokens > contextWindowTokens
                || historyReadPageSize < 1 || historyReadPageSize > 2000
                || memoryModelTimeoutSeconds < 1 || memoryModelTimeoutSeconds > 120
                || recentTurns < 1 || !Double.isFinite(tokenSafetyFactor)
                || tokenSafetyFactor < 1 || tokenSafetyFactor > 3
                || toolResultMaxTokens < 256 || toolResultMaxTokens >= maxInputTokens
                || toolRecallPageChars < 64 || toolRecallPageChars > 16000
                || toolArgumentMaxChars < 256 || toolArgumentMaxChars > 1_000_000
                || userMessageMaxChars < 256 || userMessageMaxChars > 1_000_000
                || readToolReuseSeconds < 1 || readToolReuseSeconds > 300
                || readToolReuseEntries < 1 || heapMaxChats < 1 || heapMaxChars < 1024 || historyCacheMessages < 1
                || toolCacheEntries < 1 || toolCacheEntryMaxChars < 1
                || toolCacheMaxChars < toolCacheEntryMaxChars) {
            throw new IllegalArgumentException("chat.context 配置非法，请检查输入/输出、压缩和缓存预算");
        }
    }
}
