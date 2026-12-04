/** 统一检索回归：真实 RRF、发布过滤和来源校验，ES/JDBC/模型替身提供候选，不模拟生产语义检索质量。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.dto.RagSearchHit;
import com.fancy.taxiagent.domain.entity.*;
import com.fancy.taxiagent.mapper.*;
import co.elastic.clients.elasticsearch.core.search.Hit;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingResponse;
import com.fancy.taxiagent.security.UserToken;
import com.fancy.taxiagent.security.UserTokenContext;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

class RagRetrievalTest {
    /** 上传原文到后台构建，再走统一检索；原始附件与带出处片段来自同一份输入。 */
    @Test void uploadedOriginalBuildsIntoSearchablePassagesWithProvenance() throws Exception {
        try (Fixture f = new Fixture()) {
            var scheduler = Executors.newSingleThreadScheduledExecutor();
            var workers = Executors.newSingleThreadExecutor();
            var index = new RagDocumentIndex(f.client.es, f.p);
            var worker = new RagDocumentWorker(f.db.store, new RagDocumentChunker(f.p, budget()), index, f.model, f.p, workers, scheduler);
            when(f.model.embedForResponse(anyList())).thenAnswer(call -> {
                List<String> inputs = call.getArgument(0); List<Embedding> result = new ArrayList<>();
                for (int position = 0; position < inputs.size(); position++) result.add(new Embedding(vector(1), position));
                return new EmbeddingResponse(result);
            });
            String text = "# 乘车规则\n## 取消费用\n司机接单超过五分钟后按取消费规则处理。\n## 宠物\n宠物需要放入容器。\n";
            byte[] original = text.getBytes(StandardCharsets.UTF_8);
            var admin = new RagDocumentService(f.db.store, f.p);
            try {
                UserTokenContext.set(UserToken.builder().userId(1L).role("ADMIN").build());
                var accepted = admin.upload(new MockMultipartFile("file", "乘车规则.md", "text/markdown", original), null);
                UserTokenContext.clear();
                worker.tick();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (f.db.store.active().isEmpty()) { if (System.nanoTime() >= deadline) throw new AssertionError("原文构建超时"); Thread.sleep(10); }
                List<RagSearchHit> hits = f.service.search("取消费用");
                assertThat(hits).hasSize(2).allSatisfy(hit -> assertThat(hit.source()).containsEntry("fileName", "乘车规则.md"));
                assertThat(hits).anySatisfy(hit -> {
                    assertThat(hit.content()).contains("超过五分钟");
                    assertThat(hit.source()).containsEntry("section", "乘车规则 > 取消费用").containsEntry("startLine", 2).containsEntry("endLine", 3);
                });
                UserTokenContext.set(UserToken.builder().userId(1L).role("ADMIN").build());
                assertThat(admin.download(accepted.document().documentId()).data()).containsExactly(original);
            } finally { UserTokenContext.clear(); worker.close(); workers.shutdownNow(); scheduler.shutdownNow(); }
        }
    }
    /** 同一文档两片段都能返回；多个问法共享的 FAQ 只取一条，答案取 MySQL 权威值。 */
    @Test void documentPassagesAndQaGroupsHaveSeparateDedupeRules() throws Exception {
        try (Fixture f = new Fixture()) {
            var accepted = f.db.store.enqueue(upload("规则.md", "# 规则\n取消费和宠物规则", f.p), 1);
            var claim = f.db.store.claim().orElseThrow();
            var a = chunk(claim, 0, "取消费用由业务规则决定。");
            var b = chunk(claim, 1, "宠物需要放在容器中。");
            f.client.chunks.put(a.getId(), a); f.client.chunks.put(b.getId(), b);
            f.db.store.ready(claim, 2);
            f.client.qaVector = List.of(qa("101", "10", "怎么取消"), qa("102", "10", "取消订单"));
            f.client.qaBm25 = List.of(qa("102", "10", "取消订单"), qa("101", "10", "怎么取消"));
            when(f.qa.selectList(any())).thenReturn(List.of(QaInfo.builder().groupId(10L).answer("MySQL 中的最新取消答案").build()));
            List<RagSearchHit> result = f.service.search("取消规则");
            assertThat(result).hasSize(3);
            assertThat(result).filteredOn(hit -> hit.kind() == RagSearchHit.Kind.QA).singleElement()
                    .satisfies(hit -> assertThat(hit.content()).isEqualTo("MySQL 中的最新取消答案"));
            assertThat(result).filteredOn(hit -> hit.kind() == RagSearchHit.Kind.DOCUMENT).hasSize(2).allSatisfy(hit -> {
                assertThat(hit.source()).containsEntry("documentId", accepted.document().documentId()).containsEntry("fileName", "规则.md");
                assertThat(hit.source()).containsEntry("startLine", 1).containsEntry("endLine", 2);
            });
            assertThat(f.client.searches).hasSize(4);
            assertThat(f.client.searches).filteredOn(request -> request.index().contains("qa_knowledge_base"))
                    .allSatisfy(request -> assertThat(request.source().filter().includes()).doesNotContain("answer", "questionVector"));
        }
    }
    /** 旧构建留下的片段在取候选之前排除；只有 READY 当前代次被传入 ES。 */
    @Test void pendingAndSupersededGenerationsNeverEnterCandidateWindow() throws Exception {
        try (Fixture f = new Fixture()) {
            String id = f.db.store.enqueue(upload("a.txt", "规则\n正文", f.p), 1).document().documentId();
            var old = f.db.store.claim().orElseThrow();
            var stale = chunk(old, 0, "旧构建的规则。"); f.client.chunks.put(stale.getId(), stale);
            assertThat(f.service.search("规则")).isEmpty(); assertThat(f.client.searches).hasSize(2);
            f.db.expire(id); var current = f.db.store.claim().orElseThrow();
            var fresh = chunk(current, 0, "已发布规则。"); f.client.chunks.put(fresh.getId(), fresh); f.db.store.ready(current, 1);
            assertThat(f.service.search("规则")).singleElement().satisfies(hit -> assertThat(hit.id()).isEqualTo(fresh.getId()));
        }
    }
    @Test void corruptSourceAndInvalidQueryCannotReturnAuthoritativeEvidence() throws Exception {
        try (Fixture f = new Fixture()) {
            for (String query : new String[]{"", " ", "a".repeat(2049), "规则\u0000", "\uD800"})
                assertThatThrownBy(() -> f.service.search(query)).isInstanceOf(IllegalArgumentException.class);
            assertThat(f.client.searches).isEmpty();
            var input = f.db.store.enqueue(upload("a.txt", "规则\n正文", f.p), 1);
            var claim = f.db.store.claim().orElseThrow(); f.db.store.ready(claim, 1);
            var bad = chunk(claim, 0, "规则"); bad.setSourceHash("wrong"); f.client.chunks.put(bad.getId(), bad);
            assertThatThrownBy(() -> f.service.search("规则")).isInstanceOf(IllegalStateException.class);
            assertThat(input.document().documentId()).isEqualTo(claim.documentId());
        }
    }
    @Test void vectorShapeMustMatchExistingModelAndIndex() throws Exception {
        try (Fixture f = new Fixture()) {
            when(f.model.embed(anyString())).thenReturn(new float[1024]);
            assertThatThrownBy(() -> f.service.search("规则")).isInstanceOf(IllegalStateException.class);
            when(f.model.embed(anyString())).thenReturn(new float[512]);
            assertThatThrownBy(() -> f.service.search("规则")).isInstanceOf(IllegalStateException.class);
            assertThat(f.client.searches).isEmpty();
        }
    }
    private static Hit<QaDocument> qa(String id, String group, String question) {
        QaDocument qa = new QaDocument(); qa.setId(id); qa.setGroupId(group); qa.setQuestion(question); qa.setAnswer("ES 旧答案不参与读取");
        return Hit.of(hit -> hit.index("qa_knowledge_base").id(id).source(qa));
    }
    private static final class Fixture implements AutoCloseable {
        final RagProperties p = new RagProperties();
        final RagDocumentTestDatabase db = new RagDocumentTestDatabase(p);
        final RagIndexTestClient client;
        final EmbeddingModel model = mock(EmbeddingModel.class);
        final QaInfoMapper qa = mock(QaInfoMapper.class);
        final ExecutorService executor = Executors.newFixedThreadPool(4);
        final RagService service;
        Fixture() throws Exception {
            client = new RagIndexTestClient(p);
            service = new RagService(model, client.es, qa, mock(QaElasticMapMapper.class), db.store, new RagDocumentIndex(client.es, p), p, executor);
            when(model.embed(anyString())).thenReturn(vector(1));
        }
        @Override public void close() { executor.shutdownNow(); }
    }
}
