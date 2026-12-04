/** RAG 测试公共数据：提供真实预算、合法上传和稳定向量，外部结果与生产逻辑分别构造。 */
package com.fancy.taxiagent.rag;

import com.fancy.taxiagent.agentbase.rag.*;
import com.fancy.taxiagent.agentbase.memory.*;
import com.fancy.taxiagent.config.*;
import com.fancy.taxiagent.domain.dto.*;
import com.fancy.taxiagent.domain.entity.RagDocumentChunk;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import org.springframework.mock.web.MockMultipartFile;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class RagTestFixtures {
    private RagTestFixtures() {}
    static ContextTokenBudget budget() { ChatContextProperties props = new ChatContextProperties(); props.afterPropertiesSet(); return new ContextTokenBudget(props); }
    static RagDocumentInput.Upload upload(String name, String text, RagProperties properties) {
        return RagDocumentInput.read(new MockMultipartFile("file", name, "text/plain", text.getBytes(StandardCharsets.UTF_8)), null, properties);
    }
    static float[] vector(float value) { float[] vector = new float[RagProperties.VECTOR_DIMENSIONS]; Arrays.fill(vector, value); return vector; }
    static <T> SearchResponse<T> response(List<Hit<T>> hits) {
        return SearchResponse.of(builder -> builder.took(1).timedOut(false).shards(shards -> shards.total(1).successful(1).failed(0))
                .hits(values -> values.hits(hits)));
    }
    static RagDocumentChunk chunk(RagDocumentStore.Claim claim, int ordinal, String body) {
        RagDocumentChunk chunk = new RagDocumentChunk();
        chunk.setId(claim.publicationKey() + ":" + ordinal); chunk.setDocumentId(claim.documentId()); chunk.setGeneration(claim.generation());
        chunk.setPublicationKey(claim.publicationKey()); chunk.setSourceHash(claim.sourceHash()); chunk.setOrdinal(ordinal);
        chunk.setTitle(claim.document().title()); chunk.setSection("规则"); chunk.setStartLine(1); chunk.setEndLine(2); chunk.setContent(body);
        return chunk;
    }
    static RagSearchHit evidence(String id, String file, String body) {
        return new RagSearchHit(RagSearchHit.Kind.DOCUMENT, id, body, 0.03,
                Map.of("documentId", id, "title", "业务规则", "fileName", file, "section", "取消规则", "startLine", 2, "endLine", 4));
    }
}
