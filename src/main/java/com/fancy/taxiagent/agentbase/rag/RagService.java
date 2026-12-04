/** 知识库业务入口：保留 FAQ 管理，统一问题与原文片段混合检索，来源和发布代次由服务器校验。 */
package com.fancy.taxiagent.agentbase.rag;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import co.elastic.clients.elasticsearch.core.UpdateResponse;
import co.elastic.clients.elasticsearch._types.Conflicts;
import co.elastic.clients.elasticsearch._types.Refresh;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.json.JsonData;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fancy.taxiagent.domain.dto.RagQAAddDTO;
import com.fancy.taxiagent.domain.dto.RagQADelDTO;
import com.fancy.taxiagent.domain.dto.RagQAQueryDTO;
import com.fancy.taxiagent.domain.dto.RagQAUpdateAnswerDTO;
import com.fancy.taxiagent.domain.dto.RagQAUpdateQuestionDTO;
import com.fancy.taxiagent.domain.entity.QaDocument;
import com.fancy.taxiagent.domain.entity.QaElasticMap;
import com.fancy.taxiagent.domain.entity.QaInfo;
import com.fancy.taxiagent.domain.entity.RagDocumentChunk;
import com.fancy.taxiagent.domain.dto.RagSearchHit;
import com.fancy.taxiagent.config.RagProperties;
import com.fancy.taxiagent.domain.response.PageResult;
import com.fancy.taxiagent.domain.vo.RagQAQueryVO;
import com.fancy.taxiagent.mapper.QaElasticMapMapper;
import com.fancy.taxiagent.mapper.QaInfoMapper;
import com.fancy.taxiagent.util.SnowflakeIdWorker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Service
@Slf4j
public class RagService {
    private final EmbeddingModel embeddingModel;
    private final ElasticsearchClient esClient;
    private final QaInfoMapper qaInfoMapper;
    private final QaElasticMapMapper qaElasticMapMapper;
    private final RagDocumentStore documents;
    private final RagDocumentIndex documentIndex;
    private final RagProperties properties;
    private final ExecutorService searchExecutor;

    private final SnowflakeIdWorker snowflakeIdWorker = new SnowflakeIdWorker(1, 1);

    public RagService(@Qualifier("dashscopeEmbeddingModel") EmbeddingModel embeddingModel,
                      ElasticsearchClient elasticsearchClient,
                      QaInfoMapper qaInfoMapper,
                      QaElasticMapMapper qaElasticMapMapper, RagDocumentStore documents,
                      RagDocumentIndex documentIndex, RagProperties properties,
                      @Qualifier("ragSearchExecutor") ExecutorService searchExecutor) {
        this.embeddingModel = embeddingModel;
        this.esClient = elasticsearchClient;
        this.qaInfoMapper = qaInfoMapper;
        this.qaElasticMapMapper = qaElasticMapMapper;
        this.documents = documents; this.documentIndex = documentIndex; this.properties = properties; this.searchExecutor = searchExecutor;
    }

    public PageResult<RagQAQueryVO> queryRagQA(RagQAQueryDTO dto) {
        String groupIdStr = dto == null ? null : dto.getGroupId();
        if (groupIdStr != null && !groupIdStr.isBlank()) {
            groupIdStr = groupIdStr.trim();
            Long groupId;
            try {
                groupId = Long.valueOf(groupIdStr);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("groupId格式不合法");
            }

            QaInfo info = qaInfoMapper.selectOne(new LambdaQueryWrapper<QaInfo>()
                    .eq(QaInfo::getGroupId, groupId)
                    .last("limit 1"));
            if (info == null) {
                return PageResult.<RagQAQueryVO>builder()
                        .page(1)
                        .size(0)
                        .total(0L)
                        .records(Collections.emptyList())
                        .build();
            }

            List<QaElasticMap> maps = qaElasticMapMapper.selectList(
                    new LambdaQueryWrapper<QaElasticMap>()
                            .eq(QaElasticMap::getGroupId, groupId)
                            .orderByAsc(QaElasticMap::getId)
            );
            Map<String, String> questionMap = new LinkedHashMap<>();
            if (maps != null) {
                for (QaElasticMap m : maps) {
                    if (m.getElasticId() == null) {
                        continue;
                    }
                    questionMap.put(m.getElasticId().toString(), m.getQuestion());
                }
            }

            RagQAQueryVO vo = new RagQAQueryVO();
            vo.setGroupId(groupIdStr);
            vo.setAnswer(info.getAnswer());
            vo.setQuestionMap(questionMap);

            return PageResult.<RagQAQueryVO>builder()
                    .page(1)
                    .size(1)
                    .total(1L)
                    .records(List.of(vo))
                    .build();
        }

        int p = dto == null || dto.getPage() == null ? 1 : dto.getPage();
        int s = dto == null || dto.getSize() == null ? 10 : dto.getSize();
        if (p <= 0 || s <= 0) {
            throw new IllegalArgumentException("page/size必须为正数");
        }
        int offset = (p - 1) * s;

        LambdaQueryWrapper<QaInfo> qw = new LambdaQueryWrapper<>();
        Long total = qaInfoMapper.selectCount(qw);
        if (total == null || total <= 0) {
            return PageResult.<RagQAQueryVO>builder()
                    .page(p)
                    .size(s)
                    .total(0L)
                    .records(Collections.emptyList())
                    .build();
        }

        List<QaInfo> qaInfos = qaInfoMapper.selectList(qw
                .orderByDesc(QaInfo::getId)
                .last("limit " + offset + "," + s));
        if (qaInfos == null || qaInfos.isEmpty()) {
            return PageResult.<RagQAQueryVO>builder()
                    .page(p)
                    .size(s)
                    .total(total)
                    .records(Collections.emptyList())
                    .build();
        }

        List<Long> groupIds = qaInfos.stream()
                .map(QaInfo::getGroupId)
                .filter(Objects::nonNull)
                .toList();
        Map<Long, List<QaElasticMap>> mapByGroupId = new HashMap<>();
        if (!groupIds.isEmpty()) {
            List<QaElasticMap> maps = qaElasticMapMapper.selectList(
                    new LambdaQueryWrapper<QaElasticMap>()
                            .in(QaElasticMap::getGroupId, groupIds)
                            .orderByAsc(QaElasticMap::getId)
            );
            if (maps != null && !maps.isEmpty()) {
                mapByGroupId = maps.stream()
                        .filter(m -> m.getGroupId() != null)
                        .collect(Collectors.groupingBy(QaElasticMap::getGroupId));
            }
        }

        List<RagQAQueryVO> records = new ArrayList<>(qaInfos.size());
        for (QaInfo info : qaInfos) {
            RagQAQueryVO vo = new RagQAQueryVO();
            vo.setGroupId(info.getGroupId() == null ? null : info.getGroupId().toString());
            vo.setAnswer(info.getAnswer());

            Map<String, String> questionMap = new LinkedHashMap<>();
            List<QaElasticMap> qList = mapByGroupId.getOrDefault(info.getGroupId(), Collections.emptyList());
            for (QaElasticMap m : qList) {
                if (m.getElasticId() == null) {
                    continue;
                }
                questionMap.put(m.getElasticId().toString(), m.getQuestion());
            }
            vo.setQuestionMap(questionMap);
            records.add(vo);
        }

        return PageResult.<RagQAQueryVO>builder()
                .page(p)
                .size(s)
                .total(total)
                .records(records)
                .build();
    }

    @Transactional
    public void addQA(RagQAAddDTO dto) {
        log.info("Adding QA");
        if (dto == null) {
            throw new IllegalArgumentException("dto不能为空");
        }
        if (dto.getQuestions() == null || dto.getQuestions().isEmpty()) {
            throw new IllegalArgumentException("questions不能为空");
        }
        if (dto.getAnswer() == null || dto.getAnswer().isBlank()) {
            throw new IllegalArgumentException("answer不能为空");
        }

        Long groupId = snowflakeIdWorker.nextId();
        String answer = dto.getAnswer().trim();

        List<String> questions = dto.getQuestions().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        if (questions.isEmpty()) {
            throw new IllegalArgumentException("questions不能为空");
        }
        List<String> insertedEsIds = new ArrayList<>(questions.size());
        try {
            // 先写 ES
            for (String q : questions) {
                long questionId = snowflakeIdWorker.nextId();
                String qid = Long.toString(questionId);

                QaDocument doc = new QaDocument();
                doc.setId(qid);
                doc.setGroupId(groupId.toString());
                doc.setQuestion(q);
                doc.setQuestionVector(vectorToList(embeddingModel.embed(q)));
                doc.setAnswer(answer);

                esClient.index(i -> i.index("qa_knowledge_base").id(qid).document(doc));
                insertedEsIds.add(qid);
            }
            // 再写 MySQL
            qaInfoMapper.insert(QaInfo.builder()
                    .groupId(groupId)
                    .answer(answer)
                    .build());
            for (int idx = 0; idx < insertedEsIds.size(); idx++) {
                String qid = insertedEsIds.get(idx);
                String qText = questions.get(idx);
                qaElasticMapMapper.insert(QaElasticMap.builder()
                        .groupId(groupId)
                        .elasticId(Long.valueOf(qid))
                        .question(qText)
                        .build());
            }
        } catch (Exception ex) {
            // MySQL 回滚，但 ES 需要补偿删除
            for (String id : insertedEsIds) {
                try {
                    esClient.delete(d -> d.index("qa_knowledge_base").id(id));
                } catch (Exception ignore) {
                    // best effort
                }
            }
            throw new RuntimeException("添加问答对失败", ex);
        }
    }

    @Transactional
    public void addQAs(List<RagQAAddDTO> dtos) {
        if (dtos == null || dtos.isEmpty()) {
            return;
        }
        for (RagQAAddDTO dto : dtos) {
            addQA(dto);
        }
    }

    @Transactional
    public void deleteQA(RagQADelDTO dto) {
        if (dto == null) {
            throw new IllegalArgumentException("dto不能为空");
        }
        Set<String> idSet = new HashSet<>();
        Set<Long> affectedGroupIds = new HashSet<>();
        if (dto.getGroupIds() != null && !dto.getGroupIds().isEmpty()) {
            for (String gidStr : dto.getGroupIds()) {
                if (gidStr == null || gidStr.isBlank()) {
                    continue;
                }
                Long gid;
                try {
                    gid = Long.valueOf(gidStr.trim());
                } catch (NumberFormatException e) {
                    continue;
                }
                affectedGroupIds.add(gid);

                List<QaElasticMap> maps = qaElasticMapMapper.selectList(
                        new LambdaQueryWrapper<QaElasticMap>().eq(QaElasticMap::getGroupId, gid));
                if (maps != null) {
                    for (QaElasticMap m : maps) {
                        if (m.getElasticId() != null) {
                            idSet.add(m.getElasticId().toString());
                        }
                    }
                }
            }
        }
        if (dto.getQuestionIds() != null && !dto.getQuestionIds().isEmpty()) {
            for (String qid : dto.getQuestionIds()) {
                if (qid != null && !qid.isBlank()) {
                    idSet.add(qid.trim());
                }
            }
        }
        if (idSet.isEmpty() && affectedGroupIds.isEmpty()) {
            return;
        }
        // 通过 questionIds 反查 groupIds，用于后续清理 qa_info
        Set<Long> qidLongs = idSet.stream()
                .map(s -> {
                    try {
                        return Long.valueOf(s);
                    } catch (Exception e) {
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (!qidLongs.isEmpty()) {
            List<QaElasticMap> maps = qaElasticMapMapper.selectList(
                    new LambdaQueryWrapper<QaElasticMap>().in(QaElasticMap::getElasticId, qidLongs));
            if (maps != null) {
                for (QaElasticMap m : maps) {
                    if (m.getGroupId() != null) {
                        affectedGroupIds.add(m.getGroupId());
                    }
                }
            }
        }
        // 先删 ES
        for (String id : idSet) {
            try {
                esClient.delete(d -> d.index("qa_knowledge_base").id(id));
            } catch (Exception e) {
                // ES 中可能不存在，忽略
            }
        }
        // 再删 MySQL mapping
        if (!qidLongs.isEmpty()) {
            qaElasticMapMapper.delete(new LambdaQueryWrapper<QaElasticMap>()
                    .in(QaElasticMap::getElasticId, qidLongs));
        }
        // 对于受影响的 group：若已无问题映射，则删除 qa_info
        for (Long gid : affectedGroupIds) {
            Long left = qaElasticMapMapper.selectCount(
                    new LambdaQueryWrapper<QaElasticMap>().eq(QaElasticMap::getGroupId, gid));
            if (left == null || left == 0) {
                qaInfoMapper.delete(new LambdaQueryWrapper<QaInfo>().eq(QaInfo::getGroupId, gid));
            }
        }
    }

    private static List<Float> vectorToList(float[] vector) {
        return RagVectors.checked(vector);
    }

    private static final int RRF_K = 60; // 官方默认常数
    /** 一次查询向量复用于四路召回；FAQ 按答案组去重，原文按片段去重，保留同文档多段证据。 */
    public List<RagSearchHit> search(String userQuery) {
        if (userQuery == null || userQuery.isBlank() || userQuery.length() > 2048
                || !StandardCharsets.UTF_8.newEncoder().canEncode(userQuery)
                || userQuery.codePoints().anyMatch(point -> Character.isISOControl(point) && point != '\n' && point != '\t'))
            throw new IllegalArgumentException("知识库查询为空、超过 2048 字符或格式非法");
        Map<String, RagDocumentStore.Active> ready = documents.active();
        List<Float> vector = vectorToList(embeddingModel.embed(userQuery));
        List<Supplier<List<RagSearchHit>>> branches = new ArrayList<>();
        branches.add(() -> qaCandidates(searchVectorOnly(vector, properties.getCandidateWindow())));
        branches.add(() -> qaCandidates(searchBm25Only(userQuery, properties.getCandidateWindow())));
        if (!ready.isEmpty()) {
            branches.add(() -> documentCandidates(documentIndex.vector(vector, ready.keySet(), properties.getCandidateWindow()), ready));
            branches.add(() -> documentCandidates(documentIndex.bm25(userQuery, ready.keySet(), properties.getCandidateWindow()), ready));
        }
        List<Future<List<RagSearchHit>>> pending = new ArrayList<>();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(properties.getSearchTimeoutSeconds());
        try {
            for (var branch : branches) pending.add(searchExecutor.submit(branch::get));
            List<List<RagSearchHit>> lists = new ArrayList<>();
            for (var future : pending) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) throw new TimeoutException("检索执行时间已到");
                lists.add(future.get(remaining, TimeUnit.NANOSECONDS));
            }
            List<RagSearchHit> fused = fuse(lists);
            // 候选只取问题和来源；最终少量 FAQ 才读取权威答案，不把百份长答案载入检索窗口。
            List<Long> groups = fused.stream().filter(hit -> hit.kind() == RagSearchHit.Kind.QA)
                    .map(hit -> Long.valueOf(hit.source().get("groupId").toString())).distinct().toList();
            Map<String, String> answers = new HashMap<>();
            if (!groups.isEmpty()) for (QaInfo info : qaInfoMapper.selectList(new LambdaQueryWrapper<QaInfo>().in(QaInfo::getGroupId, groups)))
                if (info.getGroupId() != null && info.getAnswer() != null && !info.getAnswer().isBlank()) answers.put(info.getGroupId().toString(), info.getAnswer());
            List<RagSearchHit> result = new ArrayList<>();
            for (RagSearchHit hit : fused) {
                if (hit.kind() == RagSearchHit.Kind.DOCUMENT) result.add(hit);
                else {
                    String answer = answers.get(hit.source().get("groupId").toString());
                    if (answer == null) throw new IllegalStateException("检索问答缺少权威答案");
                    result.add(new RagSearchHit(hit.kind(), hit.id(), answer, hit.score(), hit.source()));
                }
            }
            return List.copyOf(result);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("知识库检索已停止", stopped);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("知识库检索未完整完成", failure);
        } finally { pending.forEach(future -> { if (!future.isDone()) future.cancel(true); }); }
    }

    /** RRF 融合只采用每条候选在单路中的第一次出现，排序在同分时按稳定来源身份决定。 */
    private List<RagSearchHit> fuse(List<List<RagSearchHit>> lists) {
        Map<String, Double> scores = new HashMap<>();
        Map<String, RagSearchHit> candidates = new HashMap<>();
        for (List<RagSearchHit> list : lists) {
            Set<String> seen = new HashSet<>();
            for (int rank = 0; rank < list.size(); rank++) {
                var hit = list.get(rank);
                String key = hit.kind() + ":" + hit.id();
                if (!seen.add(key)) continue;
                scores.merge(key, 1.0 / (RRF_K + rank + 1), Double::sum); candidates.putIfAbsent(key, hit);
            }
        }
        List<String> sorted = scores.keySet().stream().sorted(Comparator.<String>comparingDouble(scores::get).reversed().thenComparing(key -> key)).toList();
        Set<String> groups = new HashSet<>(); List<RagSearchHit> result = new ArrayList<>();
        for (String key : sorted) {
            var hit = candidates.get(key);
            String identity = hit.kind() == RagSearchHit.Kind.QA ? "QA:" + hit.source().get("groupId") : key;
            if (groups.add(identity)) result.add(new RagSearchHit(hit.kind(), hit.id(), hit.content(), scores.get(key), hit.source()));
            if (result.size() == properties.getTopK()) break;
        }
        return result;
    }
    private List<RagSearchHit> qaCandidates(List<Hit<QaDocument>> hits) {
        return hits.stream().map(hit -> {
            QaDocument doc = hit.source();
            if (doc == null || hit.id() == null || !hit.id().matches("[1-9][0-9]{0,18}") || doc.getGroupId() == null
                    || !doc.getGroupId().matches("[1-9][0-9]{0,18}") || doc.getQuestion() == null || doc.getQuestion().isBlank())
                throw new IllegalStateException("问答候选来源缺失");
            Long.parseLong(doc.getGroupId());
            return new RagSearchHit(RagSearchHit.Kind.QA, hit.id(), "", 0,
                    Map.of("groupId", doc.getGroupId(), "question", doc.getQuestion()));
        }).toList();
    }
    /** 片段来源核对权威文档、代次、原文摘要与行号，ES 内容不能冒充另一份资料。 */
    private List<RagSearchHit> documentCandidates(List<Hit<RagDocumentChunk>> hits, Map<String, RagDocumentStore.Active> ready) {
        return hits.stream().map(hit -> {
            RagDocumentChunk chunk = hit.source();
            var active = chunk == null ? null : ready.get(chunk.getPublicationKey());
            if (active == null || !active.document().documentId().equals(chunk.getDocumentId()) || active.generation() != chunk.getGeneration()
                    || !active.sourceHash().equals(chunk.getSourceHash()) || chunk.getOrdinal() < 0 || chunk.getOrdinal() >= active.document().chunkCount()
                    || !Objects.equals(hit.id(), chunk.getPublicationKey() + ":" + chunk.getOrdinal()) || !Objects.equals(hit.id(), chunk.getId())
                    || chunk.getContent() == null || chunk.getContent().isBlank() || chunk.getContent().length() > 8192
                    || chunk.getSection() == null || chunk.getSection().length() > 1024 || chunk.getStartLine() < 1
                    || chunk.getEndLine() < chunk.getStartLine() || chunk.getEndLine() > active.document().lineCount())
                throw new IllegalStateException("文档检索片段与权威来源不一致");
            return new RagSearchHit(RagSearchHit.Kind.DOCUMENT, hit.id(), chunk.getContent(), 0,
                    Map.of("documentId", active.document().documentId(), "fileName", active.document().fileName(), "title", active.document().title(),
                            "section", chunk.getSection(), "startLine", chunk.getStartLine(), "endLine", chunk.getEndLine()));
        }).toList();
    }

    // 辅助方法：纯向量查询
    private List<Hit<QaDocument>> searchVectorOnly(List<Float> vector, int size) {
        try {
            return completeQa(esClient.search(s -> s
                            .index("qa_knowledge_base")
                            .knn(k -> k
                                    .field("questionVector")
                                    .queryVector(vector)
                                    .k(size)
                                    .numCandidates(size * 2) // 稍微大一点
                            )
                            .size(size) // 只要 ID 和 Source，不要去重，去重交给 Java
                            .source(src -> src.filter(f -> f.includes("id", "groupId", "question"))),
                    QaDocument.class
            ));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    // 辅助方法：纯 BM25 查询
    private List<Hit<QaDocument>> searchBm25Only(String query, int size) {
        try {
            return completeQa(esClient.search(s -> s
                            .index("qa_knowledge_base")
                            .query(q -> q
                                    .match(m -> m
                                            .field("question")
                                            .query(query)
                                    )
                            )
                            .size(size)
                            .source(src -> src.filter(f -> f.includes("id", "groupId", "question"))),
                    QaDocument.class
            ));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** FAQ 召回与文档召回采用相同的完整性边界，任何检索分片失败都不返回部分成功。 */
    private List<Hit<QaDocument>> completeQa(SearchResponse<QaDocument> response) {
        if (response.timedOut() || response.shards().failed().intValue() > 0) throw new IllegalStateException("问答检索未取得完整结果");
        return response.hits().hits();
    }

    /**
     * 场景一：更新某个 groupId 下所有文档的 answer
     * - ES: update-by-query 批量更新
     * - MySQL: 同步更新 sys_qa_info.answer
     */
    @Transactional
    public void updateAnswer(RagQAUpdateAnswerDTO dto) {
        if (dto == null) {
            throw new IllegalArgumentException("dto不能为空");
        }
        if (dto.getGroupId() == null || dto.getGroupId().isBlank()) {
            throw new IllegalArgumentException("groupId不能为空");
        }
        if (dto.getAnswer() == null || dto.getAnswer().isBlank()) {
            throw new IllegalArgumentException("answer不能为空");
        }
        String groupIdStr = dto.getGroupId().trim();
        Long groupId;
        try {
            groupId = Long.valueOf(groupIdStr);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("groupId格式不合法");
        }
        String answer = dto.getAnswer().trim();

        try {
            UpdateByQueryResponse resp = esClient.updateByQuery(u -> u
                    .index("qa_knowledge_base")
                    .query(q -> q.term(t -> t.field("groupId").value(groupIdStr)))
                    .script(s -> s
                            .lang("painless")
                            .source("ctx._source.answer = params.answer")
                            .params(Map.of("answer", JsonData.of(answer)))
                    )
                    .conflicts(Conflicts.Proceed)
                    .refresh(true)
            );
            if (resp.failures() != null && !resp.failures().isEmpty()) {
                log.warn("ES update-by-query failures, groupId={}, failures={}", groupIdStr, resp.failures().size());
                throw new RuntimeException("ES批量更新answer失败");
            }
        } catch (Exception e) {
            throw new RuntimeException("ES批量更新answer失败", e);
        }

        qaInfoMapper.update(null, new LambdaUpdateWrapper<QaInfo>()
                .set(QaInfo::getAnswer, answer)
                .eq(QaInfo::getGroupId, groupId));
    }

    /**
     * 场景二：更新某个 questionId 的 question（必须同时更新向量）
     * - ES: update 单文档部分更新（question + questionVector）
     * - MySQL: 同步更新 sys_qa_elastic_map.question
     */
    @Transactional
    public void updateQuestion(RagQAUpdateQuestionDTO dto) {
        if (dto == null) {
            throw new IllegalArgumentException("dto不能为空");
        }
        if (dto.getQuestionId() == null || dto.getQuestionId().isBlank()) {
            throw new IllegalArgumentException("questionId不能为空");
        }
        if (dto.getQuestion() == null || dto.getQuestion().isBlank()) {
            throw new IllegalArgumentException("question不能为空");
        }
        String questionIdStr = dto.getQuestionId().trim();
        Long questionId;
        try {
            questionId = Long.valueOf(questionIdStr);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("questionId格式不合法");
        }
        String question = dto.getQuestion().trim();
        List<Float> questionVector = vectorToList(embeddingModel.embed(question));

        try {
            Map<String, Object> partial = new HashMap<>();
            partial.put("question", question);
            partial.put("questionVector", questionVector);
            UpdateResponse<QaDocument> resp = esClient.update(u -> u
                    .index("qa_knowledge_base")
                    .id(questionIdStr)
                    .doc(partial)
                    .refresh(Refresh.True)
            , QaDocument.class);
            if (resp.result() == null) {
                throw new RuntimeException("ES更新question失败");
            }
        } catch (Exception e) {
            throw new RuntimeException("ES更新question失败", e);
        }

        qaElasticMapMapper.update(null, new LambdaUpdateWrapper<QaElasticMap>()
                .set(QaElasticMap::getQuestion, question)
                .eq(QaElasticMap::getElasticId, questionId));
    }
}
