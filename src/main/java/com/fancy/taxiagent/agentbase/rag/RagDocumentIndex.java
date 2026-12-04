/** 文档 ES 边界：建立正文索引、原子检查批次结果，并在向量/BM25 召回前过滤已发布的权威代次。 */
package com.fancy.taxiagent.agentbase.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.*;
import co.elastic.clients.elasticsearch._types.mapping.DenseVectorSimilarity;
import co.elastic.clients.elasticsearch._types.mapping.DynamicMapping;
import co.elastic.clients.elasticsearch._types.mapping.Property;
import co.elastic.clients.elasticsearch.core.*;
import co.elastic.clients.elasticsearch.core.search.Hit;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.entity.RagDocumentChunk;
import org.springframework.stereotype.Service;
import java.io.IOException;
import java.util.*;

@Service
public class RagDocumentIndex {
    private static final List<String> FIELDS = List.of("id", "documentId", "generation", "publicationKey", "sourceHash",
            "ordinal", "title", "section", "startLine", "endLine", "content");
    private final ElasticsearchClient es;
    private final RagProperties properties;
    private boolean initialized;
    public RagDocumentIndex(ElasticsearchClient es, RagProperties properties) { this.es = es; this.properties = properties; }

    /** 只首次校验/初始化索引，沿用项目的 IK 分词；缺插件或字段不匹配时明确失败。 */
    public synchronized void ensureReady() {
        if (initialized) return;
        try {
            if (!es.indices().exists(request -> request.index(properties.getIndex())).value()) {
                try {
                    var response = es.indices().create(request -> request.index(properties.getIndex()).mappings(mapping -> mapping
                            .dynamic(DynamicMapping.Strict)
                            .properties("id", p -> p.keyword(k -> k))
                            .properties("documentId", p -> p.keyword(k -> k))
                            .properties("generation", p -> p.long_(number -> number))
                            .properties("publicationKey", p -> p.keyword(k -> k))
                            .properties("sourceHash", p -> p.keyword(k -> k))
                            .properties("ordinal", p -> p.integer(number -> number))
                            .properties("title", p -> p.text(t -> t.analyzer("ik_smart").searchAnalyzer("ik_smart")))
                            .properties("section", p -> p.text(t -> t.analyzer("ik_smart").searchAnalyzer("ik_smart")))
                            .properties("startLine", p -> p.integer(number -> number))
                            .properties("endLine", p -> p.integer(number -> number))
                            .properties("content", p -> p.text(t -> t.analyzer("ik_smart").searchAnalyzer("ik_smart")))
                            .properties("contentVector", p -> p.denseVector(v -> v.dims(RagProperties.VECTOR_DIMENSIONS)
                                    .index(true).similarity(DenseVectorSimilarity.Cosine)))));
                    if (!response.acknowledged()) throw new IllegalStateException("文档索引创建未确认");
                } catch (ElasticsearchException concurrent) {
                    if (!"resource_already_exists_exception".equals(concurrent.error().type())) throw concurrent;
                }
            }
            var mapping = es.indices().getMapping(request -> request.index(properties.getIndex())).result().get(properties.getIndex());
            if (mapping == null) throw new IllegalStateException("文档索引映射缺失");
            requireMapping(mapping.mappings().properties());
            initialized = true;
        } catch (IOException error) { throw new IllegalStateException("文档索引初始化失败", error); }
    }

    /** 所有来源字段和检索字段均需匹配，已有同名索引不能用错误类型或分词器发布新原文。 */
    private void requireMapping(Map<String, Property> fields) {
        for (String name : List.of("id", "documentId", "publicationKey", "sourceHash"))
            if (!fields.containsKey(name) || !fields.get(name).isKeyword()) throw new IllegalStateException("文档来源索引字段不一致");
        for (String name : List.of("ordinal", "startLine", "endLine"))
            if (!fields.containsKey(name) || !fields.get(name).isInteger()) throw new IllegalStateException("文档定位索引字段不一致");
        if (!fields.containsKey("generation") || !fields.get("generation").isLong()) throw new IllegalStateException("文档代次索引字段不一致");
        for (String name : List.of("title", "section", "content")) {
            Property field = fields.get(name);
            if (field == null || !field.isText() || !"ik_smart".equals(field.text().analyzer())
                    || field.text().searchAnalyzer() != null && !"ik_smart".equals(field.text().searchAnalyzer()))
                throw new IllegalStateException("文档正文索引字段或分词器不一致");
        }
        Property vector = fields.get("contentVector");
        if (vector == null || !vector.isDenseVector() || !Objects.equals(vector.denseVector().dims(), RagProperties.VECTOR_DIMENSIONS)
                || Boolean.FALSE.equals(vector.denseVector().index())
                || vector.denseVector().similarity() != null && vector.denseVector().similarity() != DenseVectorSimilarity.Cosine)
            throw new IllegalStateException("文档向量索引字段不一致");
    }

    /** 每批使用稳定片段 ID，错误或缺项使整个构建失败；刷新完成后才允许发布 READY。 */
    public void writeBatch(List<RagDocumentChunk> chunks) {
        if (chunks.isEmpty() || chunks.size() > properties.getEmbeddingBatchSize()) throw new IllegalArgumentException("文档索引批次非法");
        BulkRequest.Builder request = new BulkRequest.Builder().index(properties.getIndex()).refresh(Refresh.WaitFor).includeSourceOnError(false);
        for (RagDocumentChunk chunk : chunks)
            request.operations(operation -> operation.index(index -> index.id(chunk.getId()).document(chunk)));
        try {
            BulkResponse response = es.bulk(request.build());
            if (response.errors() || response.items().size() != chunks.size()
                    || response.items().stream().anyMatch(item -> item.error() != null || item.status() >= 300))
                throw new IllegalStateException("文档索引批次未完整写入");
        } catch (IOException failure) { throw new IllegalStateException("文档片段索引失败", failure); }
    }

    /** kNN 的过滤在取候选前执行，旧代次和未完成文档不能挤占召回窗口。 */
    public List<Hit<RagDocumentChunk>> vector(List<Float> vector, Set<String> ready, int size) {
        if (ready.isEmpty()) return List.of();
        try {
            return complete(es.search(request -> request.index(properties.getIndex()).knn(knn -> knn.field("contentVector")
                            .queryVector(vector).k(size).numCandidates(size * 2)
                            .filter(query -> query.terms(terms -> terms.field("publicationKey")
                                    .terms(values -> values.value(ready.stream().map(FieldValue::of).toList())))))
                    .size(size).source(source -> source.filter(filter -> filter.includes(FIELDS))), RagDocumentChunk.class));
        } catch (IOException failure) { throw new IllegalStateException("文档向量检索失败", failure); }
    }
    /** 正文、标题和章节参与 BM25，同样只允许 READY 代次。 */
    public List<Hit<RagDocumentChunk>> bm25(String query, Set<String> ready, int size) {
        if (ready.isEmpty()) return List.of();
        try {
            return complete(es.search(request -> request.index(properties.getIndex()).query(root -> root.bool(bool -> bool
                            .filter(filter -> filter.terms(terms -> terms.field("publicationKey")
                                    .terms(values -> values.value(ready.stream().map(FieldValue::of).toList()))))
                            .must(match -> match.multiMatch(text -> text.query(query).fields("title^2", "section^2", "content")))))
                    .size(size).source(source -> source.filter(filter -> filter.includes(FIELDS))), RagDocumentChunk.class));
        } catch (IOException failure) { throw new IllegalStateException("文档关键词检索失败", failure); }
    }
    /** 超时和分片失败不能被当成完整规则证据，禁止用部分结果继续业务写依赖。 */
    private List<Hit<RagDocumentChunk>> complete(SearchResponse<RagDocumentChunk> response) {
        if (response.timedOut() || response.shards().failed().intValue() > 0) throw new IllegalStateException("文档检索未取得完整结果");
        return response.hits().hits();
    }
}
