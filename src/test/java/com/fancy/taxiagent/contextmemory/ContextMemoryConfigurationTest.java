/** Spring 配置测试：从真实配置绑定入口验证预算关系及独立后台队列的容量。 */
package com.fancy.taxiagent.contextmemory;

import com.fancy.taxiagent.config.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.ThreadPoolExecutor;

import static org.assertj.core.api.Assertions.*;

class ContextMemoryConfigurationTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({ChatContextProperties.class, ChatMemoryProperties.class})
    static class PropertiesConfig {}

    /** 绑定先于初始化校验，错误预算会阻止启动，队列使用拒绝策略而非调用者执行。 */
    @Test
    void bindsBudgetsAndCreatesIndependentBoundedExecutor() {
        var runner = new ApplicationContextRunner().withUserConfiguration(PropertiesConfig.class, ContextMemoryConfig.class)
                .withPropertyValues("chat.context.context-window-tokens=16384", "chat.context.max-input-tokens=12000",
                        "chat.context.response-reserve-tokens=512", "chat.context.compression-trigger-tokens=10000",
                        "chat.context.compression-target-tokens=6000", "chat.context.summary-max-tokens=1024",
                        "chat.context.summary-batch-tokens=8192", "chat.memory.worker-threads=1",
                        "chat.memory.queue-capacity=2");
        runner.run(context -> {
            assertThat(context.getStartupFailure()).isNull();
            assertThat(context.getBean(ChatContextProperties.class).getMaxInputTokens()).isEqualTo(12000);
            var executor = context.getBean("preferenceMemoryExecutor", ThreadPoolExecutor.class);
            assertThat(executor.getCorePoolSize()).isEqualTo(1);
            assertThat(executor.getQueue().remainingCapacity()).isEqualTo(2);
            assertThat(executor.getRejectedExecutionHandler()).isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
        });
        runner.withPropertyValues("chat.context.response-reserve-tokens=8192")
                .run(context -> assertThat(context.getStartupFailure()).isNotNull());
    }
}
