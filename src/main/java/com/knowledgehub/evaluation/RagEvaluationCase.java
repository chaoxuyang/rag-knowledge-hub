package com.knowledgehub.evaluation;

import java.util.List;

public record RagEvaluationCase(
        String id,
        EvaluationCategory category,
        String userId,
        String query,
        List<String> relevantFileMd5s,
        List<String> expectedAnswerKeywords,
        List<String> forbiddenFileMd5s) {

    public RagEvaluationCase {
        relevantFileMd5s = relevantFileMd5s == null ? List.of() : List.copyOf(relevantFileMd5s);
        expectedAnswerKeywords = expectedAnswerKeywords == null
                ? List.of() : List.copyOf(expectedAnswerKeywords);
        forbiddenFileMd5s = forbiddenFileMd5s == null
                ? List.of() : List.copyOf(forbiddenFileMd5s);
    }
}
