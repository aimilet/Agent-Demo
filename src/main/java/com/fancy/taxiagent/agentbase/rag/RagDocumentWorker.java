/** 持久化文档构建工作器：有界领取、分块与批量向量化，独立续租并等待真实 I/O 退出后回收活动槽。 */
package com.fancy.taxiagent.agentbase.rag;

import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.entity.RagDocumentChunk;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Slf4j
public class RagDocumentWorker {
    private final RagDocumentStore store;
    private final RagDocumentChunker chunker;
    private final RagDocumentIndex index;
    private final EmbeddingModel model;
    private final RagProperties properties;
    private final ExecutorService workers;
    private final ScheduledExecutorService scheduler;
    private final Semaphore slots;
    private final Map<String, Job> active = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private ScheduledFuture<?> poll, heartbeat;
    private static final class Job {
        final RagDocumentStore.Claim claim;
        final long started = System.nanoTime();
        final AtomicBoolean stopped = new AtomicBoolean();
        FutureTask<Void> future;
        Job(RagDocumentStore.Claim claim) { this.claim = claim; }
    }
    public RagDocumentWorker(RagDocumentStore store, RagDocumentChunker chunker, RagDocumentIndex index,
            @Qualifier("dashscopeEmbeddingModel") EmbeddingModel model, RagProperties properties,
            @Qualifier("ragDocumentExecutor") ExecutorService workers,
            @Qualifier("ragDocumentScheduler") ScheduledExecutorService scheduler) {
        this.store = store; this.chunker = chunker; this.index = index; this.model = model;
        this.properties = properties; this.workers = workers; this.scheduler = scheduler;
        slots = new Semaphore(properties.getWorkerThreads());
    }

    @PostConstruct public void start() {
        poll = scheduler.scheduleWithFixedDelay(this::tick, properties.getPollMillis(), properties.getPollMillis(), TimeUnit.MILLISECONDS);
        heartbeat = scheduler.scheduleWithFixedDelay(this::pulse, properties.getHeartbeatSeconds(), properties.getHeartbeatSeconds(), TimeUnit.SECONDS);
    }

    /** 拒绝启动时保留数据库待办；已经排队的启动也计入资源，不能提前释放活动槽。 */
    public void tick() {
        if (closed) return;
        for (int count = 0; count < properties.getWorkerThreads() && slots.tryAcquire(); count++) {
            boolean submitted = false;
            try {
                var claim = store.claim();
                if (claim.isEmpty()) return;
                Job job = new Job(claim.get());
                job.future = new FutureTask<>(() -> { process(job); return null; });
                active.put(job.claim.owner(), job);
                try {
                    workers.execute(() -> {
                        try { job.future.run(); }
                        finally { active.remove(job.claim.owner(), job); slots.release(); }
                    });
                    submitted = true;
                } catch (RejectedExecutionException rejected) {
                    active.remove(job.claim.owner(), job); store.requeue(job.claim);
                }
            } catch (RuntimeException failure) { log.warn("文档任务领取或入队失败: type={}", failure.getClass().getSimpleName()); }
            finally { if (!submitted) slots.release(); }
        }
    }

    /** 失权或达到绝对期限后停止后续派发，忽略中断的外部调用仍持有物理活动槽。 */
    public void pulse() {
        for (Job job : active.values()) {
            if (job.stopped.get()) continue;
            try {
                if (System.nanoTime() - job.started >= properties.getRunTimeoutSeconds() * 1_000_000_000L) {
                    stop(job, "文档构建超过执行期限，请重新提交同一文件");
                } else if (!store.heartbeat(job.claim)) stop(job, null);
            } catch (RuntimeException failure) {
                stop(job, null); log.warn("文档构建执行权无法确认: type={}", failure.getClass().getSimpleName());
            }
        }
    }

    /** 从权威原文构建当前代次，每次外部 I/O 前后核对执行权，最后发布完整片段集合。 */
    private void process(Job job) {
        try {
            check(job);
            byte[] original = store.original(job.claim.documentId());
            if (!RagDocumentInput.sha256(original).equals(job.claim.sourceHash())) throw new IllegalStateException("文档原文摘要不一致");
            String text = RagDocumentInput.decode(original, properties);
            List<RagDocumentChunker.Chunk> chunks = chunker.split(text, job.claim.document().fileName().toLowerCase(Locale.ROOT).endsWith(".md"));
            check(job); index.ensureReady();
            for (int from = 0; from < chunks.size(); from += properties.getEmbeddingBatchSize()) {
                List<RagDocumentChunker.Chunk> batch = chunks.subList(from, Math.min(chunks.size(), from + properties.getEmbeddingBatchSize()));
                check(job);
                var response = model.embedForResponse(batch.stream().map(chunk -> chunker.embeddingText(job.claim.document().title(), chunk)).toList());
                List<List<Float>> vectors = vectors(response, batch.size());
                check(job);
                List<RagDocumentChunk> indexed = new ArrayList<>();
                for (int position = 0; position < batch.size(); position++) {
                    var chunk = batch.get(position); var value = new RagDocumentChunk();
                    value.setId(job.claim.publicationKey() + ":" + chunk.ordinal());
                    value.setDocumentId(job.claim.documentId()); value.setGeneration(job.claim.generation());
                    value.setPublicationKey(job.claim.publicationKey()); value.setSourceHash(job.claim.sourceHash());
                    value.setOrdinal(chunk.ordinal()); value.setTitle(job.claim.document().title()); value.setSection(chunk.section());
                    value.setStartLine(chunk.startLine()); value.setEndLine(chunk.endLine()); value.setContent(chunk.content());
                    value.setContentVector(vectors.get(position)); indexed.add(value);
                }
                index.writeBatch(indexed);
            }
            check(job); store.ready(job.claim, chunks.size());
            log.info("文档构建发布完成: documentId={}, chunks={}", job.claim.documentId(), chunks.size());
        } catch (RuntimeException | Error failure) {
            if (!closed && !job.stopped.get()) fail(job, "文档分块或索引失败，请检查内容、模型与索引服务后重试");
            log.warn("文档构建结束未发布: documentId={}, type={}", job.claim.documentId(), failure.getClass().getSimpleName());
            if (failure instanceof Error fatal) throw fatal;
        }
    }

    /** 模型响应索引必须唯一且覆盖完整批次，不能把乱序或缺项向量配给错误原文。 */
    private List<List<Float>> vectors(EmbeddingResponse response, int size) {
        if (response == null || response.getResults().size() != size) throw new IllegalStateException("文档向量批次未完整返回");
        List<List<Float>> values = new ArrayList<>(Collections.nCopies(size, null));
        for (var embedding : response.getResults()) {
            if (embedding == null || embedding.getIndex() == null) throw new IllegalStateException("文档向量批次索引缺失");
            int position = embedding.getIndex();
            if (position < 0 || position >= size || values.get(position) != null) throw new IllegalStateException("文档向量批次索引非法");
            values.set(position, RagVectors.checked(embedding.getOutput()));
        }
        return List.copyOf(values);
    }
    private void check(Job job) {
        if (closed || job.stopped.get() || Thread.currentThread().isInterrupted()) throw new IllegalStateException("文档构建已停止");
        store.requireLive(job.claim);
    }
    private void fail(Job job, String reason) {
        try { store.failed(job.claim, reason); }
        catch (RuntimeException failure) { log.warn("文档失败状态未能保存，由租约恢复: type={}", failure.getClass().getSimpleName()); }
    }
    /** 停止只记录一次，执行权不确定时保留持久化租约供接管，绝不清除另一实例的状态。 */
    private void stop(Job job, String reason) {
        if (job.stopped.compareAndSet(false, true)) {
            if (reason != null) fail(job, reason);
            job.future.cancel(true);
        }
    }
    /** 停止本地工作，未完成任务保留租约供其他实例接管，不把进程关闭当作原文永久失败。 */
    @PreDestroy public void close() {
        closed = true;
        if (poll != null) poll.cancel(false);
        if (heartbeat != null) heartbeat.cancel(false);
        active.values().forEach(job -> stop(job, null));
    }
}
