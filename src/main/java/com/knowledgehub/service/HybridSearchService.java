package com.knowledgehub.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import com.knowledgehub.client.EmbeddingClient;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.entity.EsDocument;
import com.knowledgehub.entity.SearchResult;
import com.knowledgehub.exception.CustomException;
import com.knowledgehub.model.DocumentVector;
import com.knowledgehub.model.FileUpload;
import com.knowledgehub.model.User;
import com.knowledgehub.repository.DocumentVectorRepository;
import com.knowledgehub.repository.FileUploadRepository;
import com.knowledgehub.repository.UserRepository;
import com.knowledgehub.retrieval.RetrievalPath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 真正的双路混合检索：BM25 与 Dense Vector 独立召回，RRF 融合，
 * 再由 Cross-Encoder 对候选证据重排。
 */
@Service
public class HybridSearchService {

    private static final Logger logger = LoggerFactory.getLogger(HybridSearchService.class);

    private final ElasticsearchClient esClient;
    private final EmbeddingClient embeddingClient;
    private final UserRepository userRepository;
    private final OrgTagCacheService orgTagCacheService;
    private final FileUploadRepository fileUploadRepository;
    private final DocumentVectorRepository vectorRepository;
    private final RrfFusionService rrfFusionService;
    private final CrossEncoderReranker crossEncoderReranker;
    private final RagProperties ragProperties;

    public HybridSearchService(ElasticsearchClient esClient,
                               EmbeddingClient embeddingClient,
                               UserRepository userRepository,
                               OrgTagCacheService orgTagCacheService,
                               FileUploadRepository fileUploadRepository,
                               DocumentVectorRepository vectorRepository,
                               RrfFusionService rrfFusionService,
                               CrossEncoderReranker crossEncoderReranker,
                               RagProperties ragProperties) {
        this.esClient = esClient;
        this.embeddingClient = embeddingClient;
        this.userRepository = userRepository;
        this.orgTagCacheService = orgTagCacheService;
        this.fileUploadRepository = fileUploadRepository;
        this.vectorRepository = vectorRepository;
        this.rrfFusionService = rrfFusionService;
        this.crossEncoderReranker = crossEncoderReranker;
        this.ragProperties = ragProperties;
    }

    public List<SearchResult> searchWithPermission(String query, String userId, int topK) {
        return searchWithPlan(
                query, userId, List.of(), topK, RetrievalPath.HYBRID);
    }

    public List<SearchResult> searchWithPlan(String query, String userId,
                                             List<String> domains, int topK,
                                             boolean treeMode) {
        return searchWithPlan(query, userId, domains, topK,
                treeMode ? RetrievalPath.TREE : RetrievalPath.HYBRID);
    }

    public List<SearchResult> searchWithPlan(String query, String userId,
                                             List<String> domains, int topK,
                                             RetrievalPath retrievalPath) {
        String userDbId = getUserDbId(userId);
        List<String> effectiveTags = getUserEffectiveOrgTags(userId);
        return execute(query, userDbId, effectiveTags, domains,
                topK, retrievalPath, false);
    }

    /**
     * 未登录搜索严格限制在公开文档。
     */
    public List<SearchResult> search(String query, int topK) {
        return execute(query, null, List.of(), List.of(),
                topK, RetrievalPath.HYBRID, true);
    }

    /**
     * Deep 路径合并多条子查询后再次按原问题进行重排。
     */
    public List<SearchResult> rerank(String originalQuery,
                                     List<SearchResult> candidates, int topK) {
        return rerank(originalQuery, candidates, topK, RetrievalPath.DEEP);
    }

    public List<SearchResult> rerank(String originalQuery,
                                     List<SearchResult> candidates, int topK,
                                     RetrievalPath retrievalPath) {
        List<SearchResult> deduplicated = deduplicate(candidates);
        int rerankSize = Math.min(
                ragProperties.getRetrieval().getCandidateSize(),
                deduplicated.size());
        List<SearchResult> reranked = crossEncoderReranker.rerank(
                originalQuery,
                deduplicated.stream().limit(rerankSize).toList(),
                rerankSize);
        return selectEvidence(reranked, retrievalPath, topK);
    }

    private List<SearchResult> execute(String query, String userDbId,
                                       List<String> effectiveTags,
                                       List<String> domains, int topK,
                                       RetrievalPath retrievalPath,
                                       boolean publicOnly) {
        int candidateSize = Math.max(topK,
                ragProperties.getRetrieval().getCandidateSize());
        boolean treeMode = retrievalPath == RetrievalPath.TREE;
        String indexName = retrievalPath == RetrievalPath.HYBRID
                ? ElasticsearchService.FLAT_INDEX
                : ElasticsearchService.HIERARCHICAL_INDEX;
        try {
            List<SearchResult> sparse = bm25Recall(
                    indexName, query, userDbId, effectiveTags, domains,
                    candidateSize, treeMode, publicOnly);
            List<SearchResult> dense = denseRecall(
                    indexName, query, userDbId, effectiveTags, domains,
                    candidateSize, publicOnly);
            List<SearchResult> fused = rrfFusionService.fuse(sparse, dense);
            if (treeMode) {
                fused = expandSectionSiblings(fused, candidateSize);
            }
            List<SearchResult> results = retrievalPath == RetrievalPath.HYBRID
                    ? selectEvidence(fused, retrievalPath, topK)
                    : fused.stream().limit(topK).toList();
            attachFileNames(results);
            logger.info("检索完成 query={}, path={}, index={}, bm25={}, dense={}, fused={}, returned={}",
                    query, retrievalPath, indexName, sparse.size(), dense.size(),
                    fused.size(), results.size());
            return results;
        } catch (Exception e) {
            logger.error("混合检索失败，降级为 BM25: {}", query, e);
            try {
                List<SearchResult> fallback = bm25Recall(
                        indexName, query, userDbId, effectiveTags, domains,
                        topK, treeMode, publicOnly);
                attachFileNames(fallback);
                return fallback;
            } catch (Exception fallbackError) {
                logger.error("BM25 降级检索也失败", fallbackError);
                return List.of();
            }
        }
    }

    private List<SearchResult> bm25Recall(String indexName,
                                          String query, String userDbId,
                                          List<String> effectiveTags,
                                          List<String> domains, int size,
                                          boolean treeMode,
                                          boolean publicOnly) throws Exception {
        SearchResponse<EsDocument> response = esClient.search(search -> search
                        .index(indexName)
                        .query(q -> q.bool(root -> {
                            root.must(must -> must.bool(content -> {
                                content.should(should -> should.match(match -> match
                                        .field("textContent").query(query).boost(1.0f)));
                                content.should(should -> should.match(match -> match
                                        .field("sectionTitle").query(query)
                                        .boost(treeMode ? 4.0f : 1.8f)));
                                content.should(should -> should.match(match -> match
                                        .field("sectionSummary").query(query)
                                        .boost(treeMode ? 2.5f : 1.2f)));
                                content.should(should -> should.match(match -> match
                                        .field("entities").query(query).boost(1.5f)));
                                content.minimumShouldMatch("1");
                                return content;
                            }));
                            root.filter(buildPermissionQuery(
                                    userDbId, effectiveTags, publicOnly));
                            addDomainBoost(root, domains);
                            return root;
                        }))
                        .size(size),
                EsDocument.class);
        return mapHits(response, "BM25");
    }

    private List<SearchResult> denseRecall(String indexName,
                                           String query, String userDbId,
                                           List<String> effectiveTags,
                                           List<String> domains, int size,
                                           boolean publicOnly) throws Exception {
        List<Float> queryVector = embedToVectorList(query);
        if (queryVector == null) {
            return List.of();
        }
        int numCandidates = Math.max(size * 3, size);
        Query permissionQuery = buildPermissionQuery(
                userDbId, effectiveTags, publicOnly);
        SearchResponse<EsDocument> response = esClient.search(search -> {
            search.index(indexName);
            search.knn(knn -> knn.field("vector")
                    .queryVector(queryVector)
                    .k(size)
                    .numCandidates(numCandidates)
                    .filter(permissionQuery));
            search.size(size);
            return search;
        }, EsDocument.class);
        return mapHits(response, "DENSE");
    }

    private Query buildPermissionQuery(String userDbId,
                                       List<String> effectiveTags,
                                       boolean publicOnly) {
        if (publicOnly) {
            return Query.of(query -> query.term(term ->
                    term.field("public").value(true)));
        }
        return Query.of(query -> query.bool(permission -> {
            permission.should(should -> should.term(term ->
                    term.field("userId").value(userDbId)));
            permission.should(should -> should.term(term ->
                    term.field("public").value(true)));
            effectiveTags.forEach(tag -> permission.should(should ->
                    should.term(term -> term.field("orgTag").value(tag))));
            permission.minimumShouldMatch("1");
            return permission;
        }));
    }

    private void addDomainBoost(BoolQuery.Builder root, List<String> domains) {
        for (String domain : domains) {
            root.should(should -> should.term(term ->
                    term.field("semanticTags").value(domain).boost(2.0f)));
        }
    }

    private List<SearchResult> mapHits(SearchResponse<EsDocument> response,
                                       String channel) {
        return response.hits().hits().stream()
                .filter(hit -> hit.source() != null)
                .map(hit -> {
                    EsDocument source = hit.source();
                    SearchResult result = new SearchResult(
                            source.getFileMd5(),
                            source.getChunkId(),
                            source.getTextContent(),
                            hit.score(),
                            source.getUserId(),
                            source.getOrgTag(),
                            source.isPublic());
                    result.setParentNodeId(source.getParentNodeId());
                    result.setSectionTitle(source.getSectionTitle());
                    result.setSectionPath(source.getSectionPath());
                    result.setPageNumber(source.getPageNumber());
                    result.setRetrievalChannel(channel);
                    return result;
                })
                .toList();
    }

    /**
     * Tree 路径先命中章节，再展开同章节相邻叶子，避免只取到孤立切片。
     */
    private List<SearchResult> expandSectionSiblings(List<SearchResult> seeds, int limit) {
        Map<String, SearchResult> expanded = new LinkedHashMap<>();
        Map<String, Double> sectionScores = new LinkedHashMap<>();
        for (SearchResult seed : seeds) {
            expanded.put(key(seed), seed);
            if (seed.getParentNodeId() != null && seed.getFileMd5() != null) {
                sectionScores.merge(
                        seed.getFileMd5() + ":" + seed.getParentNodeId(),
                        safeScore(seed), Math::max);
            }
        }

        Map<String, List<String>> parentsByFile = seeds.stream()
                .filter(seed -> seed.getFileMd5() != null
                        && seed.getParentNodeId() != null)
                .collect(Collectors.groupingBy(
                        SearchResult::getFileMd5,
                        LinkedHashMap::new,
                        Collectors.mapping(
                                SearchResult::getParentNodeId,
                                Collectors.collectingAndThen(
                                        Collectors.toCollection(java.util.LinkedHashSet::new),
                                        ArrayList::new))));
        for (Map.Entry<String, List<String>> entry : parentsByFile.entrySet()) {
            List<DocumentVector> siblings = vectorRepository
                    .findByFileMd5AndParentNodeIdInOrderByChunkId(
                            entry.getKey(), entry.getValue());
            for (DocumentVector sibling : siblings) {
                String siblingKey = sibling.getFileMd5() + ":" + sibling.getChunkId();
                if (expanded.containsKey(siblingKey)) {
                    continue;
                }
                double parentScore = sectionScores.getOrDefault(
                        sibling.getFileMd5() + ":" + sibling.getParentNodeId(), 0.0);
                SearchResult result = new SearchResult(
                        sibling.getFileMd5(), sibling.getChunkId(),
                        sibling.getTextContent(), parentScore * 0.92,
                        sibling.getUserId(), sibling.getOrgTag(), sibling.isPublic());
                result.setParentNodeId(sibling.getParentNodeId());
                result.setSectionTitle(sibling.getSectionTitle());
                result.setSectionPath(sibling.getSectionPath());
                result.setPageNumber(sibling.getPageNumber());
                result.setRetrievalChannel("TREE_EXPAND");
                expanded.put(siblingKey, result);
                if (expanded.size() >= limit) {
                    return new ArrayList<>(expanded.values());
                }
            }
        }
        return new ArrayList<>(expanded.values());
    }

    private List<SearchResult> deduplicate(List<SearchResult> candidates) {
        Map<String, SearchResult> unique = new LinkedHashMap<>();
        candidates.stream()
                .sorted((left, right) -> Double.compare(
                        safeScore(right), safeScore(left)))
                .forEach(item -> unique.putIfAbsent(key(item), item));
        return new ArrayList<>(unique.values());
    }

    /**
     * 简单查询最多保留同一文件两个片段；Deep 路径优先保证跨文档证据覆盖。
     * 若候选文档数不足，再按原排序回填，确保结果数量稳定。
     */
    private List<SearchResult> selectEvidence(
            List<SearchResult> candidates,
            RetrievalPath retrievalPath,
            int topK) {
        int maximumPerFile = switch (retrievalPath) {
            case DEEP -> 1;
            case HYBRID -> 2;
            case TREE -> Math.max(1, topK);
        };
        List<SearchResult> selected = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        Set<String> selectedKeys = new java.util.HashSet<>();
        for (SearchResult candidate : candidates) {
            String fileKey = candidate.getFileMd5() == null
                    ? "unknown:" + key(candidate)
                    : candidate.getFileMd5();
            if (counts.getOrDefault(fileKey, 0) >= maximumPerFile) {
                continue;
            }
            selected.add(candidate);
            selectedKeys.add(key(candidate));
            counts.merge(fileKey, 1, Integer::sum);
            if (selected.size() >= topK) {
                return selected;
            }
        }
        for (SearchResult candidate : candidates) {
            if (selectedKeys.add(key(candidate))) {
                selected.add(candidate);
            }
            if (selected.size() >= topK) {
                break;
            }
        }
        return selected;
    }

    private double safeScore(SearchResult result) {
        return result.getScore() == null ? 0.0 : result.getScore();
    }

    private String key(SearchResult result) {
        return result.getFileMd5() + ":" + result.getChunkId();
    }

    private List<Float> embedToVectorList(String text) {
        try {
            List<float[]> vectors = embeddingClient.embed(List.of(text));
            if (vectors == null || vectors.isEmpty()) {
                return null;
            }
            List<Float> values = new ArrayList<>(vectors.get(0).length);
            for (float value : vectors.get(0)) {
                values.add(value);
            }
            return values;
        } catch (Exception e) {
            logger.warn("查询向量生成失败: {}", e.getMessage());
            return null;
        }
    }

    private List<String> getUserEffectiveOrgTags(String userId) {
        try {
            User user = findUser(userId);
            return orgTagCacheService.getUserEffectiveOrgTags(user.getUsername());
        } catch (Exception e) {
            logger.warn("获取有效组织标签失败，按无组织权限处理: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    private String getUserDbId(String userId) {
        User user = findUser(userId);
        return user.getId().toString();
    }

    private User findUser(String userId) {
        try {
            return userRepository.findById(Long.parseLong(userId))
                    .orElseThrow(() -> new CustomException(
                            "User not found with ID: " + userId, HttpStatus.NOT_FOUND));
        } catch (NumberFormatException ignored) {
            return userRepository.findByUsername(userId)
                    .orElseThrow(() -> new CustomException(
                            "User not found: " + userId, HttpStatus.NOT_FOUND));
        }
    }

    private void attachFileNames(List<SearchResult> results) {
        if (results.isEmpty()) {
            return;
        }
        try {
            Set<String> md5Set = results.stream()
                    .map(SearchResult::getFileMd5)
                    .filter(value -> value != null)
                    .collect(Collectors.toSet());
            Map<String, String> names = fileUploadRepository
                    .findByFileMd5In(new ArrayList<>(md5Set)).stream()
                    .collect(Collectors.toMap(
                            FileUpload::getFileMd5,
                            FileUpload::getFileName,
                            (left, right) -> left));
            results.forEach(result -> result.setFileName(names.get(result.getFileMd5())));
        } catch (Exception e) {
            logger.warn("补充文件名失败: {}", e.getMessage());
        }
    }
}
