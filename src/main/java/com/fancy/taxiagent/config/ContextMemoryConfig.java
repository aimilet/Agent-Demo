/** 后台线程装配：偏好整理使用独立有界队列，拒绝时不在请求线程执行模型。 */
package com.fancy.taxiagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
public class ContextMemoryConfig {
    /** 调度线程只查询持久化待办和入队，不调用整理模型。 */
    @Bean(name = "preferenceMemoryScheduler", destroyMethod = "shutdown")
    public ScheduledExecutorService preferenceMemoryScheduler() {
        return Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "preference-memory-poll");
            thread.setDaemon(true);
            return thread;
        });
    }

    @Bean(name = "preferenceMemoryExecutor", destroyMethod = "shutdown")
    public ExecutorService preferenceMemoryExecutor(ChatMemoryProperties properties) {
        AtomicInteger sequence = new AtomicInteger();
        ThreadFactory threads = task -> {
            Thread thread = new Thread(task, "preference-memory-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(properties.getWorkerThreads(), properties.getWorkerThreads(), 0,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(properties.getQueueCapacity()), threads,
                new ThreadPoolExecutor.AbortPolicy());
    }
}
