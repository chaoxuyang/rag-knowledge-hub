package com.knowledgehub.retrieval;

import java.util.ArrayList;
import java.util.List;

/**
 * Query Planner 的可观测输出，也是检索链路的执行计划。
 */
public record QueryPlan(
        String originalQuery,
        String rewrittenQuery,
        String intent,
        String complexity,
        List<String> domains,
        RetrievalPath retrievalPath,
        List<String> subQueries,
        int maxIterations) {

    public QueryPlan {
        domains = domains == null ? List.of() : List.copyOf(domains);
        subQueries = subQueries == null ? List.of() : List.copyOf(subQueries);
    }

    public static QueryPlan hybrid(String query) {
        return new QueryPlan(
                query, query, "FACTUAL", "SIMPLE", List.of(),
                RetrievalPath.HYBRID, new ArrayList<>(), 1);
    }
}
