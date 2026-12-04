/** 文档索引边界回归：保留真实请求构造，验证旧映射不匹配和 ES 部分失败不能形成可用规则证据。 */
package com.fancy.taxiagent.rag;

import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fancy.taxiagent.agentbase.rag.RagDocumentIndex;
import com.fancy.taxiagent.agentbase.rag.RagVectors;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.entity.RagDocumentChunk;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

class RagDocumentIndexTest {
    /** 同名索引的正文、代次或向量类型错误，在模型和批量写入之前明确拒绝。 */
    @Test void incompatibleExistingMappingsFailBeforeWriting() throws Exception {
        var properties = new RagProperties();
        var client = new RagIndexTestClient(properties);
        new RagDocumentIndex(client.es, properties).ensureReady();
        TypeMapping correct = client.mapping;
        Map<String, Property> incompatible = Map.of(
                "title", Property.of(property -> property.text(text -> text.analyzer("standard"))),
                "generation", Property.of(property -> property.keyword(keyword -> keyword)),
                "contentVector", Property.of(property -> property.denseVector(vector -> vector.dims(512))));
        for (var replacement : incompatible.entrySet()) {
            Map<String, Property> fields = new HashMap<>(correct.properties());
            fields.put(replacement.getKey(), replacement.getValue());
            client.mapping = TypeMapping.of(mapping -> mapping.properties(fields));
            assertThatThrownBy(new RagDocumentIndex(client.es, properties)::ensureReady).isInstanceOf(IllegalStateException.class);
        }
        assertThat(client.batches).isEmpty();
    }

    /** 即使响应中带有命中，超时或分片失败的向量/BM25 分支也不能被当作完整结果。 */
    @Test void timedOutAndFailedShardResponsesAreRejected() throws Exception {
        var properties = new RagProperties();
        var client = new RagIndexTestClient(properties);
        var index = new RagDocumentIndex(client.es, properties);
        Hit<RagDocumentChunk> hit = Hit.of(value -> value.index(properties.getIndex()).id("document:1:0").source(new RagDocumentChunk()));
        for (boolean timedOut : List.of(false, true)) {
            SearchResponse<RagDocumentChunk> incomplete = SearchResponse.of(response -> response.took(1).timedOut(timedOut)
                    .shards(shards -> shards.total(1).successful(timedOut ? 1 : 0).failed(timedOut ? 0 : 1))
                    .hits(hits -> hits.hits(List.of(hit))));
            when(client.es.search(any(SearchRequest.class), eq(RagDocumentChunk.class))).thenReturn(incomplete);
            assertThatThrownBy(() -> index.vector(RagVectors.checked(vector(1)), Set.of("document:1"), 5)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> index.bm25("取消规则", Set.of("document:1"), 5)).isInstanceOf(IllegalStateException.class);
        }
    }
}
