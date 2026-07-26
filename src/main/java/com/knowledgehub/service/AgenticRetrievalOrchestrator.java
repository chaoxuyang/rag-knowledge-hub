package com.knowledgehub.service;

import com.knowledgehub.entity.SearchResult;
import com.knowledgehub.retrieval.AgenticRetrievalResult;
import com.knowledgehub.retrieval.EvidenceAssessment;
import com.knowledgehub.retrieval.QueryPlan;
import com.knowledgehub.retrieval.RetrievalPath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Agentic RAG 检索闭环：规划 -> 并行检索 -> 证据判定 -> Gap Query 补证。
 */
@Service
public class AgenticRetrievalOrchestrator {

    private static final Logger logger =
            LoggerFactory.getLogger(AgenticRetrievalOrchestrator.class);

    private final QueryPlannerService queryPlannerService;
    private final HybridSearchService hybridSearchService;
    private final EvidenceGraderService evidenceGraderService;
    private final Executor retrievalExecutor;

    public AgenticRetrievalOrchestrator(
            QueryPlannerService queryPlannerService,
            HybridSearchService hybridSearchService,
            EvidenceGraderService evidenceGraderService,
            @Qualifier("ragRetrievalExecutor") Executor retrievalExecutor) {
        this.queryPlannerService = queryPlannerService;
        this.hybridSearchService = hybridSearchService;
        this.evidenceGraderService = evidenceGraderService;
        this.retrievalExecutor = retrievalExecutor;
    }

    public AgenticRetrievalResult retrieve(String query, String userId, int topK) {
        QueryPlan plan = queryPlannerService.plan(query);
        if (plan.retrievalPath() != RetrievalPath.DEEP) {
            List<SearchResult> results = hybridSearchService.searchWithPlan(
                    plan.rewrittenQuery(), userId, plan.domains(), topK,
                    plan.retrievalPath());
            EvidenceAssessment evidence = evidenceGraderService.assess(
                    query, results, false);
            return new AgenticRetrievalResult(
                    plan, results, evidence, 1, List.of(plan.rewrittenQuery()));
        }

        List<String> executedQueries = new ArrayList<>();
        List<SearchResult> allCandidates = new ArrayList<>();
        List<String> initialQueries = plan.subQueries().isEmpty()
                ? List.of(plan.rewrittenQuery()) : plan.subQueries();
        allCandidates.addAll(parallelRetrieve(
                initialQueries, userId, plan.domains(), executedQueries));

        int iterations = 1;
        EvidenceAssessment assessment = evidenceGraderService.assess(
                query, allCandidates, true);
        while (!assessment.sufficient() && iterations < plan.maxIterations()) {
            List<String> gapQueries = assessment.gapQueries().isEmpty()
                    ? queryPlannerService.generateGapQueries(
                            query, assessment.missingAspects())
                    : assessment.gapQueries();
            gapQueries = gapQueries.stream()
                    .filter(item -> !executedQueries.contains(item))
                    .toList();
            if (gapQueries.isEmpty()) {
                break;
            }
            allCandidates.addAll(parallelRetrieve(
                    gapQueries, userId, plan.domains(), executedQueries));
            iterations++;
            assessment = evidenceGraderService.assess(query, allCandidates, true);
        }

        List<SearchResult> finalResults = hybridSearchService.rerank(
                query, allCandidates, topK, RetrievalPath.DEEP);
        EvidenceAssessment finalAssessment = evidenceGraderService.assess(
                query, finalResults, true);
        logger.info("Agentic 检索完成 path={}, iterations={}, queries={}, sufficient={}",
                plan.retrievalPath(), iterations, executedQueries,
                finalAssessment.sufficient());
        return new AgenticRetrievalResult(
                plan, finalResults, finalAssessment, iterations, executedQueries);
    }

    private List<SearchResult> parallelRetrieve(
            List<String> queries, String userId, List<String> domains,
            List<String> executedQueries) {
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(queries));
        executedQueries.addAll(unique);
        List<CompletableFuture<List<SearchResult>>> futures = unique.stream()
                .map(subQuery -> CompletableFuture.supplyAsync(
                        () -> hybridSearchService.searchWithPlan(
                                subQuery, userId, domains, 10,
                                RetrievalPath.DEEP),
                        retrievalExecutor)
                        .orTimeout(45, TimeUnit.SECONDS)
                        .exceptionally(error -> {
                            logger.warn("子查询检索失败 query={}: {}",
                                    subQuery, error.getMessage());
                            return List.of();
                        }))
                .toList();
        return futures.stream()
                .flatMap(future -> future.join().stream())
                .toList();
    }
}
