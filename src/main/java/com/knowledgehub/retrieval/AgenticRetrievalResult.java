package com.knowledgehub.retrieval;

import com.knowledgehub.entity.SearchResult;

import java.util.List;

public record AgenticRetrievalResult(
        QueryPlan plan,
        List<SearchResult> results,
        EvidenceAssessment evidence,
        int iterations,
        List<String> executedQueries) {

    public AgenticRetrievalResult {
        results = results == null ? List.of() : List.copyOf(results);
        executedQueries = executedQueries == null ? List.of() : List.copyOf(executedQueries);
    }
}
