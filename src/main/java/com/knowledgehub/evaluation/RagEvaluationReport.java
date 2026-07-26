package com.knowledgehub.evaluation;

import java.util.List;
import java.util.Map;

public record RagEvaluationReport(
        int totalCases,
        double recallAt5,
        double mrrAt5,
        double answerAccuracy,
        double noAnswerAccuracy,
        double isolationPassRate,
        long averageLatencyMs,
        Map<EvaluationCategory, Double> categoryAccuracy,
        List<EvaluationCaseResult> cases) {
}
