package com.knowledgehub.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowledgehub.client.DeepSeekClient;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.entity.SearchResult;
import com.knowledgehub.retrieval.EvidenceAssessment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 判断已召回证据能否支持回答，并在不足时生成缺口描述和 Gap Query。
 */
@Service
public class EvidenceGraderService {

    private static final Logger logger = LoggerFactory.getLogger(EvidenceGraderService.class);
    private static final Pattern WORD_PATTERN =
            Pattern.compile("[\\p{IsHan}]{2,}|[A-Za-z0-9_-]{2,}");

    private final DeepSeekClient deepSeekClient;
    private final JsonResponseParser jsonParser;
    private final RagProperties ragProperties;

    public EvidenceGraderService(DeepSeekClient deepSeekClient,
                                 JsonResponseParser jsonParser,
                                 RagProperties ragProperties) {
        this.deepSeekClient = deepSeekClient;
        this.jsonParser = jsonParser;
        this.ragProperties = ragProperties;
    }

    public EvidenceAssessment assess(String query, List<SearchResult> evidence,
                                     boolean requireMultipleDocuments) {
        if (evidence == null || evidence.isEmpty()) {
            return new EvidenceAssessment(
                    false, 0.0, "没有召回到可用证据",
                    List.of(query), List.of(query + " 相关事实"));
        }
        if (deepSeekClient.isConfigured()) {
            try {
                return assessWithLlm(query, evidence, requireMultipleDocuments);
            } catch (Exception e) {
                logger.warn("证据判定模型调用失败，降级到覆盖率规则: {}", e.getMessage());
            }
        }
        return assessWithRules(query, evidence, requireMultipleDocuments);
    }

    private EvidenceAssessment assessWithLlm(String query,
                                             List<SearchResult> evidence,
                                             boolean requireMultipleDocuments) {
        String context = evidence.stream().limit(12)
                .map(item -> "[%s#%s] %s".formatted(
                        item.getFileMd5(), item.getChunkId(),
                        abbreviate(item.getTextContent(), 600)))
                .collect(Collectors.joining("\n"));
        String output = deepSeekClient.complete(
                "你是 RAG 证据审查器，只判断证据是否足以回答，不要回答原问题，只输出 JSON。",
                """
                JSON 格式：
                {"sufficient":true,"confidence":0.0,
                 "reason":"判断原因","missingAspects":["缺失事实"],
                 "gapQueries":["用于补证的独立检索词，最多4个"]}
                需要多份独立证据：%s
                问题：%s
                候选证据：
                %s
                """.formatted(requireMultipleDocuments, query, context));
        JsonNode node = jsonParser.parse(output);
        return new EvidenceAssessment(
                node.path("sufficient").asBoolean(false),
                node.path("confidence").asDouble(0.0),
                node.path("reason").asText("模型证据判定"),
                stringList(node.path("missingAspects"), 6),
                stringList(node.path("gapQueries"), 4));
    }

    EvidenceAssessment assessWithRules(String query, List<SearchResult> evidence,
                                       boolean requireMultipleDocuments) {
        Set<String> queryTerms = terms(query);
        String evidenceText = evidence.stream()
                .map(SearchResult::getTextContent)
                .collect(Collectors.joining(" "))
                .toLowerCase(Locale.ROOT);
        List<String> missing = queryTerms.stream()
                .filter(term -> !evidenceText.contains(term))
                .toList();
        double coverage = queryTerms.isEmpty()
                ? 0.5
                : (double) (queryTerms.size() - missing.size()) / queryTerms.size();
        long distinctDocuments = evidence.stream()
                .map(item -> item.getFileMd5() + ":"
                        + (item.getParentNodeId() == null
                        ? "document" : item.getParentNodeId()))
                .distinct().count();
        double diversity = requireMultipleDocuments
                ? Math.min(1.0, distinctDocuments / 2.0)
                : 1.0;
        double amount = Math.min(1.0, evidence.size() / 4.0);
        double confidence = 0.60 * coverage + 0.25 * amount + 0.15 * diversity;
        boolean sufficient = confidence >= ragProperties.getRetrieval()
                .getEvidenceThreshold()
                && (!requireMultipleDocuments || distinctDocuments >= 2);
        List<String> gapQueries = missing.stream()
                .limit(ragProperties.getRetrieval().getMaxSubQueries())
                .map(term -> query + " " + term)
                .toList();
        return new EvidenceAssessment(
                sufficient,
                Math.round(confidence * 1000.0) / 1000.0,
                "查询要点覆盖率 %.0f%%，证据来自 %d 个独立章节/文档"
                        .formatted(coverage * 100, distinctDocuments),
                missing,
                gapQueries);
    }

    private Set<String> terms(String text) {
        LinkedHashSet<String> terms = new LinkedHashSet<>();
        Matcher matcher = WORD_PATTERN.matcher(
                text == null ? "" : text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String value = matcher.group();
            if (value.codePoints().allMatch(codePoint ->
                    Character.UnicodeScript.of(codePoint)
                            == Character.UnicodeScript.HAN) && value.length() > 4) {
                for (int i = 0; i < value.length() - 1; i += 2) {
                    terms.add(value.substring(i, Math.min(value.length(), i + 2)));
                }
            } else {
                terms.add(value);
            }
        }
        return terms;
    }

    private List<String> stringList(JsonNode node, int limit) {
        List<String> values = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(item -> {
                if (item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText().trim());
                }
            });
        }
        return values.stream().distinct().limit(limit).toList();
    }

    private String abbreviate(String text, int length) {
        if (text == null) {
            return "";
        }
        return text.substring(0, Math.min(text.length(), length));
    }
}
