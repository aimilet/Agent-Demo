/** RAG 线程装配：检索和文档构建分开使用有界执行器，轮询与续租不排在外部模型 I/O 后面。 */
package com.fancy.taxiagent.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@Configuration
public class RagConfig {
    /** 前台检索使用独立有界池，超时取消不启动无界后继检索。 */
    @Bean(name = "ragSearchExecutor", destroyMethod = "shutdown")
    public ExecutorService searchExecutor(RagProperties properties) {
        return bounded(properties.getSearchThreads(), properties.getSearchQueueCapacity(), "rag-search-");
    }

    /** 文档模型 I/O 只占后台工作线程，不阻塞上传响应或会话执行器。 */
    @Bean(name = "ragDocumentExecutor", destroyMethod = "shutdown")
    public ExecutorService documentExecutor(RagProperties properties) {
        return bounded(properties.getWorkerThreads(), properties.getWorkerThreads(), "rag-document-");
    }

    /** 续租独立于文档向量化，慢供应商调用不能导致健康工作被错误接管。 */
    @Bean(name = "ragDocumentScheduler", destroyMethod = "shutdown")
    public ScheduledExecutorService scheduler() {
        return Executors.newScheduledThreadPool(2, task -> {
            Thread thread = new Thread(task, "rag-document-poll"); thread.setDaemon(true); return thread;
        });
    }

    /** 工作线程与排队长度同时受限，过载立即拒绝，由调用层保存待办或返回受控失败。 */
    private ExecutorService bounded(int threads, int capacity, String name) {
        AtomicInteger sequence = new AtomicInteger();
        return new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(capacity), task -> {
            Thread thread = new Thread(task, name + sequence.incrementAndGet()); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }
}
