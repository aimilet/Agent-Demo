/** 邮箱资源配置：约束排队、活动执行、事件保存与租约，不把每个会话绑定到专用线程。 */
package com.fancy.taxiagent.config;

import lombok.Data;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "chat.mailbox")
public class ChatMailboxProperties implements InitializingBean {
    private int workerThreads = 4;
    private int maxActiveRuns = 32;
    private int queueCapacity = 64;
    private int pendingPerChat = 32;
    private int pollMillis = 250;
    private int leaseSeconds = 30;
    private int heartbeatSeconds = 5;
    private int runTimeoutSeconds = 300;
    private int maxWaitSeconds = 600;
    private int eventPageSize = 64;
    private int eventMaxChars = 1_000_000;
    private int messageChunkChars = 512;
    private int maxDelegations = 4;
    private int maxModelCalls = 16;
    private int maxToolCalls = 48;
    private long totalInputTokens = 524288;
    private long reservedOutputTokens = 65536;

    /** 启动时拒绝无法安全续租或会制造无界积压的参数。 */
    @Override
    public void afterPropertiesSet() {
        if (workerThreads < 1 || workerThreads > 64 || maxActiveRuns < workerThreads || maxActiveRuns > 1024
                || queueCapacity < 1 || queueCapacity > 4096 || pendingPerChat < 1 || pendingPerChat > 1024
                || pollMillis < 50 || pollMillis > 5000 || leaseSeconds < 10 || leaseSeconds > 300
                || heartbeatSeconds < 1 || heartbeatSeconds * 3L >= leaseSeconds
                || runTimeoutSeconds < leaseSeconds || runTimeoutSeconds > 3600
                || maxWaitSeconds < 1 || maxWaitSeconds > 86400 || eventPageSize < 1 || eventPageSize > 256
                || eventMaxChars < 4096 || eventMaxChars > 10_000_000
                || messageChunkChars < 64 || messageChunkChars > 4096 || maxDelegations < 1 || maxDelegations > 4
                || maxModelCalls < 1 || maxModelCalls > 128 || maxToolCalls < 1 || maxToolCalls > 512
                || totalInputTokens < 4096 || totalInputTokens > 16777216 || reservedOutputTokens < 4096 || reservedOutputTokens > 1048576) {
            throw new IllegalArgumentException("chat.mailbox 配置非法，请检查队列、执行期限和租约关系");
        }
    }
}
