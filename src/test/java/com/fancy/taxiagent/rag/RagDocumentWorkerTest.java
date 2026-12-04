/** 原文构建回归：真实工作器、存储、分块和 ES 请求；供应商/JDBC 替身验证批次、发布完整性和真实资源退出。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.dto.RagDocumentInfo;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

class RagDocumentWorkerTest {
    /** 原文行号、稳定片段身份和乱序响应向量都正确落入索引；READY 在全部批次之后出现。 */
    @Test void successfulBatchesPublishCompleteDocumentAndAlignResponseIndices() throws Exception {
        try (Fixture f = new Fixture()) {
            String text = "# 乘车规则\n" + "取消费按照业务规则计费。".repeat(100);
            String id = f.db.store.enqueue(upload("规则.md", text, f.p), 1).document().documentId();
            f.worker.tick(); waitUntil(() -> f.db.store.get(id).status() == RagDocumentInfo.Status.READY);
            var info = f.db.store.get(id);
            assertThat(info.chunkCount()).isGreaterThan(1); assertThat(f.client.chunks).hasSize(info.chunkCount());
            assertThat(f.client.batches).allSatisfy(batch -> assertThat(batch.operations()).hasSizeLessThanOrEqualTo(2));
            for (var batch : f.client.batches) for (int index = 0; index < batch.operations().size(); index++) {
                var value = (com.fancy.taxiagent.domain.entity.RagDocumentChunk) batch.operations().get(index).index().document();
                assertThat(value.getContentVector().getFirst()).isEqualTo((float) index + 1);
                assertThat(value.getSection()).isEqualTo("乘车规则"); assertThat(value.getStartLine()).isPositive();
            }
            assertThat(f.db.store.active()).hasSize(1);
        }
    }
    /** 第二批出错后第一批仍在 ES，但没有 READY 代次，实际召回请求不会读取这些残留片段。 */
    @Test void partialBulkFailureNeverPublishesResidualChunks() throws Exception {
        try (Fixture f = new Fixture()) {
            f.client.failBatch = 2;
            String id = f.db.store.enqueue(upload("a.txt", "有内容的长段落。".repeat(200), f.p), 1).document().documentId();
            f.worker.tick(); waitUntil(() -> f.db.store.get(id).status() == RagDocumentInfo.Status.FAILED);
            assertThat(f.client.chunks).isNotEmpty(); assertThat(f.db.store.active()).isEmpty();
            assertThat(f.index.vector(RagVectors.checked(vector(1)), f.db.store.active().keySet(), 10)).isEmpty();
            assertThat(f.client.searches).isEmpty();
        }
    }
    @Test void incompleteOrInvalidEmbeddingResultsFailBeforePublication() throws Exception {
        for (boolean missing : List.of(false, true)) try (Fixture f = new Fixture()) {
            if (missing) when(f.model.embedForResponse(anyList())).thenReturn(new EmbeddingResponse(List.of()));
            else when(f.model.embedForResponse(anyList())).thenReturn(new EmbeddingResponse(List.of(new Embedding(new float[1024], 0))));
            String id = f.db.store.enqueue(upload("a.txt", "实际正文", f.p), 1).document().documentId();
            f.worker.tick(); waitUntil(() -> f.db.store.get(id).status() == RagDocumentInfo.Status.FAILED);
            assertThat(f.db.store.active()).isEmpty(); assertThat(f.client.chunks).isEmpty();
        }
    }
    /** 失权取消时模型忽略中断，下一任务仍等待实际模型调用退出；旧 owner 不能改写新状态。 */
    @Test void lostOwnerRetainsSlotUntilUninterruptibleModelCallExits() throws Exception {
        try (Fixture f = new Fixture()) {
            String id = f.db.store.enqueue(upload("first.txt", "实际正文", f.p), 1).document().documentId();
            CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
            when(f.model.embedForResponse(anyList())).thenAnswer(call -> {
                entered.countDown(); awaitIgnoringInterrupt(release); return embeddings(call.getArgument(0));
            });
            f.worker.tick();
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                f.db.expire(id); var newer = f.db.store().claim().orElseThrow(); f.worker.pulse();
                String next = f.db.store.enqueue(upload("second.txt", "第二份文档正文", f.p), 1).document().documentId();
                f.worker.tick(); Thread.sleep(100);
                assertThat(f.db.store.get(next).status()).isEqualTo(RagDocumentInfo.Status.QUEUED);
                release.countDown();
                waitUntil(() -> { f.worker.tick(); return f.db.store.get(next).status() == RagDocumentInfo.Status.READY; });
                assertThat(f.db.store.get(id).status()).isEqualTo(RagDocumentInfo.Status.INDEXING);
                assertThat(f.db.rows.get(id).get("generation")).isEqualTo(newer.generation());
            } finally { release.countDown(); }
        }
    }
    private static EmbeddingResponse embeddings(List<String> inputs) {
        List<Embedding> results = new ArrayList<>();
        for (int index = inputs.size() - 1; index >= 0; index--) results.add(new Embedding(vector(index + 1), index));
        return new EmbeddingResponse(results);
    }
    private static void awaitIgnoringInterrupt(CountDownLatch latch) throws Exception {
        boolean stopped = false; long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        try {
            while (latch.getCount() != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new AssertionError("模型测试等待超时");
                try { if (!latch.await(remaining, TimeUnit.NANOSECONDS)) throw new AssertionError("模型测试等待超时"); }
                catch (InterruptedException ignored) { stopped = true; }
            }
        } finally { if (stopped) Thread.currentThread().interrupt(); }
    }
    private static void waitUntil(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) { if (System.nanoTime() >= deadline) throw new AssertionError("等待构建状态超时"); Thread.sleep(10); }
    }
    private static final class Fixture implements AutoCloseable {
        final RagProperties p = new RagProperties();
        final RagDocumentTestDatabase db;
        final RagIndexTestClient client;
        final RagDocumentIndex index;
        final EmbeddingModel model = mock(EmbeddingModel.class);
        final ExecutorService workers = Executors.newSingleThreadExecutor();
        final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
        final RagDocumentWorker worker;
        Fixture() throws Exception {
            p.setWorkerThreads(1); p.setEmbeddingBatchSize(2); p.setChunkMaxChars(128); p.setChunkMaxTokens(128); p.setOverlapTokens(16);
            db = new RagDocumentTestDatabase(p); client = new RagIndexTestClient(p); index = new RagDocumentIndex(client.es, p);
            worker = new RagDocumentWorker(db.store, new RagDocumentChunker(p, budget()), index, model, p, workers, scheduler);
            when(model.embedForResponse(anyList())).thenAnswer(call -> embeddings(call.getArgument(0)));
        }
        @Override public void close() { worker.close(); workers.shutdownNow(); scheduler.shutdownNow(); }
    }
}
