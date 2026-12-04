/** 邮箱线程装配：工作线程只启动异步 Agent，轮询与续租独立运行，拒绝时保留数据库待办。 */
package com.fancy.taxiagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
public class ChatMailboxConfig {
    /** 数据库轮询与活动运行续租不能排在模型调用之后。 */
    @Bean(name = "chatMailboxScheduler", destroyMethod = "shutdown")
    public ScheduledExecutorService scheduler() {
        return Executors.newScheduledThreadPool(2, task -> {
            Thread thread = new Thread(task, "chat-mailbox-poll");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 有界启动队列不在拒绝时占用提交请求的线程。 */
    @Bean(name = "chatMailboxExecutor", destroyMethod = "shutdown")
    public ExecutorService executor(ChatMailboxProperties properties) {
        AtomicInteger sequence = new AtomicInteger();
        return new ThreadPoolExecutor(properties.getWorkerThreads(), properties.getWorkerThreads(), 0,
                TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(properties.getQueueCapacity()), task -> {
                    Thread thread = new Thread(task, "chat-mailbox-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /** 复合专家启动使用独立有界队列，父请求不占线程等待自己的邮箱或子执行。 */
    @Bean(name = "chatChildExecutor", destroyMethod = "shutdown")
    public ExecutorService childExecutor() {
        return new ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), task -> {
            Thread thread = new Thread(task, "chat-child-start"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }
}
