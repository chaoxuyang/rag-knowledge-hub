package com.knowledgehub.evaluation;

import com.knowledgehub.retrieval.RetrievalPath;

import java.util.List;

public record EvaluationCaseResult(
        String id,
        EvaluationCategory category,
        double recallAt5,
        double reciprocalRankAt5,
        boolean answerCorrect,
        boolean isolationPassed,
        boolean evidenceSufficient,
        RetrievalPath retrievalPath,
        int iterations,
        long latencyMs,
        List<String> returnedFileMd5s,
        String generatedAnswer) {
}
