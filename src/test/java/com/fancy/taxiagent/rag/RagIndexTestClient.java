/** ES 外部夹具：执行生产请求构造并保存写入片段，替换网络、分词与向量排名，不代表真实 Elasticsearch 检索。 */
package com.fancy.taxiagent.rag;

import co.elastic.clients.elasticsearch.*;
import co.elastic.clients.elasticsearch.core.*;
import co.elastic.clients.elasticsearch.core.bulk.*;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.indices.*;
import co.elastic.clients.elasticsearch.indices.get_mapping.IndexMappingRecord;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.transport.endpoints.BooleanResponse;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.entity.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.fancy.taxiagent.rag.RagTestFixtures.*;

final class RagIndexTestClient {
    final ElasticsearchClient es = mock(ElasticsearchClient.class);
    final ElasticsearchIndicesClient indices = mock(ElasticsearchIndicesClient.class);
    final Map<String, RagDocumentChunk> chunks = new ConcurrentHashMap<>();
    final List<SearchRequest> searches = new CopyOnWriteArrayList<>();
    final List<BulkRequest> batches = new CopyOnWriteArrayList<>();
    final AtomicInteger writes = new AtomicInteger();
    List<Hit<QaDocument>> qaVector = List.of(), qaBm25 = List.of();
    boolean exists;
    TypeMapping mapping;
    int failBatch;
    @SuppressWarnings("unchecked")
    RagIndexTestClient(RagProperties p) throws Exception {
        when(es.indices()).thenReturn(indices);
        // SDK 的 Function 重载为 final；保留真实构造器，只替换实际请求对象的网络边界。
        when(indices.exists(any(co.elastic.clients.elasticsearch.indices.ExistsRequest.class))).thenAnswer(call -> new BooleanResponse(exists));
        when(indices.create(any(CreateIndexRequest.class))).thenAnswer(call -> {
            CreateIndexRequest request = call.getArgument(0);
            mapping = request.mappings(); exists = true;
            return CreateIndexResponse.of(response -> response.index(p.getIndex()).acknowledged(true).shardsAcknowledged(true));
        });
        when(indices.getMapping(any(GetMappingRequest.class))).thenAnswer(call -> GetMappingResponse.of(response ->
                response.result(p.getIndex(), IndexMappingRecord.of(record -> record.mappings(mapping)))));
        when(es.bulk(any(BulkRequest.class))).thenAnswer(call -> {
            BulkRequest request = call.getArgument(0); batches.add(request);
            int number = writes.incrementAndGet();
            List<BulkResponseItem> items = new ArrayList<>();
            for (var operation : request.operations()) {
                RagDocumentChunk chunk = (RagDocumentChunk) operation.index().document();
                boolean failed = failBatch > 0 && number == failBatch;
                if (!failed) chunks.put(chunk.getId(), chunk);
                items.add(BulkResponseItem.of(item -> item.operationType(OperationType.Index).index(p.getIndex())
                        .id(chunk.getId()).status(failed ? 500 : 201)));
            }
            return BulkResponse.of(result -> result.took(1).errors(failBatch > 0 && number == failBatch).items(items));
        });
        when(es.search(any(SearchRequest.class), eq(QaDocument.class))).thenAnswer(call -> {
            SearchRequest request = call.getArgument(0); searches.add(request);
            return response(request.knn().isEmpty() ? qaBm25 : qaVector);
        });
        when(es.search(any(SearchRequest.class), eq(RagDocumentChunk.class))).thenAnswer(call -> {
            SearchRequest request = call.getArgument(0); searches.add(request);
            var filter = request.knn().isEmpty() ? request.query().bool().filter().getFirst() : request.knn().getFirst().filter().getFirst();
            Set<String> published = new HashSet<>(filter.terms().terms().value().stream().map(value -> value.stringValue()).toList());
            List<Hit<RagDocumentChunk>> hits = chunks.values().stream().filter(chunk -> published.contains(chunk.getPublicationKey()))
                    .sorted(Comparator.comparingInt(RagDocumentChunk::getOrdinal)).limit(request.size())
                    .map(chunk -> Hit.<RagDocumentChunk>of(hit -> hit.index(p.getIndex()).id(chunk.getId()).source(chunk))).toList();
            return response(hits);
        });
    }
}
