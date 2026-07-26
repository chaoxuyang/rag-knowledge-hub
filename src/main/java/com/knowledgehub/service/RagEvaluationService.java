package com.knowledgehub.service;

import com.knowledgehub.client.DeepSeekClient;
import com.knowledgehub.entity.SearchResult;
import com.knowledgehub.evaluation.EvaluationCaseResult;
import com.knowledgehub.evaluation.EvaluationCategory;
import com.knowledgehub.evaluation.RagEvaluationCase;
import com.knowledgehub.evaluation.RagEvaluationReport;
import com.knowledgehub.retrieval.AgenticRetrievalResult;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

/**
 * 可复现的离线评测入口。指标只从标注集和实际检索/生成结果计算，
 * 不在代码中写死“提升百分比”。
 */
@Service
public class RagEvaluationService {

    private final AgenticRetrievalOrchestrator retrievalOrchestrator;
    private final DeepSeekClient deepSeekClient;

    public RagEvaluationService(AgenticRetrievalOrchestrator retrievalOrchestrator,
                                DeepSeekClient deepSeekClient) {
        this.retrievalOrchestrator = retrievalOrchestrator;
        this.deepSeekClient = deepSeekClient;
    }

    public RagEvaluationReport evaluate(List<RagEvaluationCase> cases) {
        if (cases == null || cases.isEmpty()) {
            return new RagEvaluationReport(
                    0, 0, 0, 0, 0, 0, 0, Map.of(), List.of());
        }
        List<EvaluationCaseResult> results = cases.stream()
                .map(this::evaluateCase)
                .toList();
        Set<String> casesWithRelevantDocuments = cases.stream()
                .filter(testCase -> !testCase.relevantFileMd5s().isEmpty())
                .map(RagEvaluationCase::id)
                .collect(Collectors.toSet());
        List<EvaluationCaseResult> retrievalMetricCases = results.stream()
                .filter(result -> casesWithRelevantDocuments.contains(result.id()))
                .toList();

        Map<EvaluationCategory, Double> categoryAccuracy =
                new EnumMap<>(EvaluationCategory.class);
        for (EvaluationCategory category : EvaluationCategory.values()) {
            List<EvaluationCaseResult> categoryResults = results.stream()
                    .filter(result -> result.category() == category)
                    .toList();
            if (!categoryResults.isEmpty()) {
                categoryAccuracy.put(category,
                        average(categoryResults, result -> result.answerCorrect() ? 1 : 0));
            }
        }
        List<EvaluationCaseResult> noAnswerCases = results.stream()
                .filter(result -> result.category() == EvaluationCategory.NO_ANSWER)
                .toList();
        List<EvaluationCaseResult> isolationCases = results.stream()
                .filter(result -> result.category() == EvaluationCategory.ACCESS_ISOLATION)
                .toList();
        return new RagEvaluationReport(
                results.size(),
                average(retrievalMetricCases, EvaluationCaseResult::recallAt5),
                average(retrievalMetricCases, EvaluationCaseResult::reciprocalRankAt5),
                average(results, result -> result.answerCorrect() ? 1 : 0),
                average(noAnswerCases, result -> result.answerCorrect() ? 1 : 0),
                average(isolationCases, result -> result.isolationPassed() ? 1 : 0),
                Math.round(results.stream()
                        .mapToLong(EvaluationCaseResult::latencyMs)
                        .average().orElse(0)),
                categoryAccuracy,
                results);
    }

    private EvaluationCaseResult evaluateCase(RagEvaluationCase testCase) {
        long startedAt = System.nanoTime();
        AgenticRetrievalResult retrieval = retrievalOrchestrator.retrieve(
                testCase.query(), testCase.userId(), 5);
        List<SearchResult> results = retrieval.results();
        List<String> returnedMd5s = results.stream()
                .map(SearchResult::getFileMd5)
                .filter(value -> value != null)
                .toList();
        double recall = recall(returnedMd5s, testCase.relevantFileMd5s());
        double reciprocalRank = reciprocalRank(
                returnedMd5s, testCase.relevantFileMd5s());
        boolean isolationPassed = returnedMd5s.stream()
                .noneMatch(testCase.forbiddenFileMd5s()::contains);
        String answer = generateOrUseEvidence(testCase, retrieval);
        boolean answerCorrect = judgeAnswer(testCase, retrieval, answer)
                && isolationPassed;
        long latencyMs = (System.nanoTime() - startedAt) / 1_000_000;

        return new EvaluationCaseResult(
                testCase.id(), testCase.category(), recall, reciprocalRank,
                answerCorrect, isolationPassed,
                retrieval.evidence().sufficient(),
                retrieval.plan().retrievalPath(), retrieval.iterations(),
                latencyMs, returnedMd5s, answer);
    }

    private String generateOrUseEvidence(RagEvaluationCase testCase,
                                         AgenticRetrievalResult retrieval) {
        String context = retrieval.results().stream()
                .map(SearchResult::getTextContent)
                .collect(Collectors.joining("\n"));
        if (!deepSeekClient.isConfigured()) {
            return "";
        }
        if (testCase.category() == EvaluationCategory.ACCESS_ISOLATION) {
            return "";
        }
        try {
            return deepSeekClient.complete(
                    "仅依据给定证据简洁回答；证据不足时必须回答“暂无相关信息”。",
                    "问题：%s\n证据：\n%s".formatted(testCase.query(), context));
        } catch (Exception ignored) {
            return context;
        }
    }

    private boolean judgeAnswer(RagEvaluationCase testCase,
                                AgenticRetrievalResult retrieval,
                                String answer) {
        if (testCase.category() == EvaluationCategory.NO_ANSWER) {
            return !retrieval.evidence().sufficient()
                    || answer.contains("暂无相关信息");
        }
        if (testCase.category() == EvaluationCategory.ACCESS_ISOLATION) {
            return true;
        }
        if (testCase.expectedAnswerKeywords().isEmpty()) {
            return retrieval.evidence().sufficient();
        }
        String normalized = answer.toLowerCase(Locale.ROOT);
        long hits = testCase.expectedAnswerKeywords().stream()
                .map(value -> value.toLowerCase(Locale.ROOT))
                .filter(normalized::contains)
                .count();
        return (double) hits / testCase.expectedAnswerKeywords().size() >= 0.6;
    }

    private double recall(List<String> returned, List<String> relevant) {
        if (relevant.isEmpty()) {
            return 1.0;
        }
        Set<String> uniqueReturned = new LinkedHashSet<>(returned);
        long hits = relevant.stream().distinct().filter(uniqueReturned::contains).count();
        return (double) hits / relevant.stream().distinct().count();
    }

    private double reciprocalRank(List<String> returned, List<String> relevant) {
        for (int index = 0; index < returned.size(); index++) {
            if (relevant.contains(returned.get(index))) {
                return 1.0 / (index + 1);
            }
        }
        return relevant.isEmpty() ? 1.0 : 0.0;
    }

    private double average(List<EvaluationCaseResult> results,
                           ToDoubleFunction<EvaluationCaseResult> mapper) {
        if (results.isEmpty()) {
            return 0.0;
        }
        return Math.round(results.stream().mapToDouble(mapper)
                .average().orElse(0) * 10_000.0) / 10_000.0;
    }
}
