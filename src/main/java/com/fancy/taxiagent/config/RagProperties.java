/** 文档 RAG 配置：限制上传、分块、向量批次和后台资源，与既有上下文预算及 ES 索引配合。 */
package com.fancy.taxiagent.config;

import lombok.Data;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "rag.documents")
public class RagProperties implements InitializingBean {
    public static final int VECTOR_DIMENSIONS = 1024;
    private String index = "rag_document_chunks";
    private int maxFileBytes = 2 * 1024 * 1024;
    private int maxTextChars = 1_000_000;
    private int maxChunks = 4096;
    private int chunkMaxChars = 2048;
    private int chunkMaxTokens = 512;
    private int overlapTokens = 64;
    private int embeddingBatchSize = 10;
    private int workerThreads = 2;
    private int pollMillis = 1000;
    private int leaseSeconds = 120;
    private int heartbeatSeconds = 10;
    private int runTimeoutSeconds = 900;
    private int searchThreads = 4;
    private int searchQueueCapacity = 64;
    private int searchTimeoutSeconds = 30;
    private int candidateWindow = 100;
    private int topK = 5;

    /** text-embedding-v4 一批最多十条；所有配置在启动时拒绝无界或不能安全续租的值。 */
    @Override public void afterPropertiesSet() {
        if (index == null || !index.matches("[a-z0-9][a-z0-9_-]{0,62}") || index.equals("qa_knowledge_base")
                || maxFileBytes < 1 || maxFileBytes > 8 * 1024 * 1024 || maxTextChars < 1 || maxTextChars > 4_000_000
                || maxChunks < 1 || maxChunks > 8192 || chunkMaxChars < 128 || chunkMaxChars > 8192
                || chunkMaxTokens < 128 || chunkMaxTokens > 2048 || overlapTokens < 0 || (long) overlapTokens * 2 >= chunkMaxTokens
                || embeddingBatchSize < 1 || embeddingBatchSize > 10 || workerThreads < 1 || workerThreads > 4
                || pollMillis < 100 || pollMillis > 10000 || leaseSeconds < 30 || leaseSeconds > 600
                || heartbeatSeconds < 1 || (long) heartbeatSeconds * 3 >= leaseSeconds
                || runTimeoutSeconds < leaseSeconds || runTimeoutSeconds > 3600
                || searchThreads < 2 || searchThreads > 16 || searchQueueCapacity < 4 || searchQueueCapacity > 1024
                || searchTimeoutSeconds < 1 || searchTimeoutSeconds > 120 || candidateWindow < 5 || candidateWindow > 1000
                || topK < 1 || topK > 10 || topK > candidateWindow) {
            throw new IllegalArgumentException("rag.documents 配置非法，请检查上传、分块、批次和执行预算");
        }
    }
}
