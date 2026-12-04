/** 后台偏好配置：限制提取批次和工作队列，避免记忆模型拖住对话及订单超时线程。 */
package com.fancy.taxiagent.config;

import lombok.Data;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "chat.memory")
public class ChatMemoryProperties implements InitializingBean {
    private boolean enabled = true;
    private int workerThreads = 2;
    private int queueCapacity = 64;
    private int batchMessages = 64;
    private int extractionInputTokens = 8192;
    private int extractionOutputTokens = 1024;
    private int pollIntervalSeconds = 30;
    private int maxBatchesPerTask = 4;

    /** 启动时校验线程、队列与提取参数，拒绝无界或不合理的资源配置。 */
    @Override
    public void afterPropertiesSet() {
        if (workerThreads < 1 || workerThreads > 8 || queueCapacity < 1 || queueCapacity > 2048
                || batchMessages < 1 || batchMessages > 512 || extractionInputTokens < 1024
                || extractionInputTokens > 100000 || extractionOutputTokens < 256
                || extractionOutputTokens > 8192 || pollIntervalSeconds < 1 || pollIntervalSeconds > 3600
                || maxBatchesPerTask < 1 || maxBatchesPerTask > 16) {
            throw new IllegalArgumentException("chat.memory 配置非法");
        }
    }
}
