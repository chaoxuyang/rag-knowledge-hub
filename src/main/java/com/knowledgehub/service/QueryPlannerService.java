package com.knowledgehub.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowledgehub.client.DeepSeekClient;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.retrieval.QueryPlan;
import com.knowledgehub.retrieval.RetrievalPath;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 查询规划器：识别知识域与复杂度，并在 Hybrid、Tree、Deep 三条路径间路由。
 */
@Service
public class QueryPlannerService {

    private static final Logger logger = LoggerFactory.getLogger(QueryPlannerService.class);
    private static final Pattern DEEP_PATTERN = Pattern.compile(
            ".*(比较|对比|分别|综合|关系|影响|原因|为什么|如何.*又|跨文档|多跳|共同点|差异|"
                    + "\\bcompare\\b|\\bcontrast\\b|\\brelationship\\b|\\bcombined\\b|"
                    + "\\btogether\\b|\\bboth\\b|\\brespectively\\b|\\bmulti-hop\\b|"
                    + "\\bacross (?:the )?(?:documents|sources)\\b|\\bdifference\\b).*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern TREE_PATTERN = Pattern.compile(
            ".*(第.{0,8}[章节页]|哪一章|哪个章节|全文|目录|结构|概述|总结|主要内容|按章节|"
                    + "\\bsummary\\b|\\bsummarize\\b|\\boutline\\b|\\bchapter\\b|"
                    + "\\bsection\\b|\\bplaybook\\b|\\brunbook\\b|\\btimeline\\b).*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SAME_DOCUMENT_PATTERN = Pattern.compile(
            ".*\\b(meeting|thread|notes|runbook|playbook|draft spec|release notes|"
                    + "document|timeline)\\b.*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INTERROGATIVE_PATTERN = Pattern.compile(
            "\\b(what|which|who|when|where|why|how|do we|does the)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final List<String> DOMAIN_DICTIONARY = List.of(
            "财务", "人力资源", "研发", "运维", "法务", "销售", "市场",
            "产品", "安全", "数据库", "人工智能", "项目管理", "合同");

    private final DeepSeekClient deepSeekClient;
    private final JsonResponseParser jsonParser;
    private final RagProperties ragProperties;

    public QueryPlannerService(DeepSeekClient deepSeekClient,
                               JsonResponseParser jsonParser,
                               RagProperties ragProperties) {
        this.deepSeekClient = deepSeekClient;
        this.jsonParser = jsonParser;
        this.ragProperties = ragProperties;
    }

    public QueryPlan plan(String query) {
        if (deepSeekClient.isConfigured()) {
            try {
                return llmPlan(query);
            } catch (Exception e) {
                logger.warn("Query Planner 模型调用失败，降级到规则路由: {}", e.getMessage());
            }
        }
        return heuristicPlan(query);
    }

    public List<String> generateGapQueries(String originalQuery, List<String> missingAspects) {
        if (missingAspects == null || missingAspects.isEmpty()) {
            return List.of(originalQuery);
        }
        return missingAspects.stream()
                .limit(ragProperties.getRetrieval().getMaxSubQueries())
                .map(aspect -> originalQuery + " " + aspect)
                .toList();
    }

    private QueryPlan llmPlan(String query) {
        String output = deepSeekClient.complete(
                "你是企业知识库 Query Planner，只输出合法 JSON，不回答问题。",
                """
                为查询生成检索计划。路径规则：
                HYBRID=单一事实或明确关键词；
                TREE=需要按文档/章节结构定位、概述长文档；
                DEEP=跨文档、多跳、比较或需要多份证据。
                JSON 格式：
                {"rewrittenQuery":"消歧后的查询","intent":"FACTUAL|SUMMARY|COMPARISON|REASONING",
                 "complexity":"SIMPLE|MEDIUM|COMPLEX","domains":["知识域标签"],
                 "retrievalPath":"HYBRID|TREE|DEEP","subQueries":["最多4个可独立检索的问题"]}
                查询：%s
                """.formatted(query));
        JsonNode node = jsonParser.parse(output);
        RetrievalPath path = parsePath(node.path("retrievalPath").asText());
        List<String> subQueries = stringList(node.path("subQueries"),
                ragProperties.getRetrieval().getMaxSubQueries());
        if (path == RetrievalPath.DEEP && subQueries.isEmpty()) {
            subQueries = heuristicSubQueries(query);
        }
        return new QueryPlan(
                query,
                text(node, "rewrittenQuery", query),
                text(node, "intent", "FACTUAL"),
                text(node, "complexity", path == RetrievalPath.DEEP ? "COMPLEX" : "SIMPLE"),
                stringList(node.path("domains"), 6),
                path,
                subQueries,
                path == RetrievalPath.DEEP
                        ? ragProperties.getRetrieval().getMaxAgentIterations() : 1);
    }

    QueryPlan heuristicPlan(String query) {
        String normalized = query == null ? "" : query.trim();
        RetrievalPath path;
        String intent;
        String complexity;
        int interrogativeCount = countMatches(
                INTERROGATIVE_PATTERN.matcher(normalized));
        if (SAME_DOCUMENT_PATTERN.matcher(normalized).matches()
                && interrogativeCount >= 2) {
            path = RetrievalPath.TREE;
            intent = "SUMMARY";
            complexity = "MEDIUM";
        } else if (DEEP_PATTERN.matcher(normalized).matches()
                || interrogativeCount >= 2
                || normalized.split("[，,；;？?]").length >= 3) {
            path = RetrievalPath.DEEP;
            intent = normalized.contains("比较") || normalized.contains("对比")
                    ? "COMPARISON" : "REASONING";
            complexity = "COMPLEX";
        } else if (TREE_PATTERN.matcher(normalized).matches()) {
            path = RetrievalPath.TREE;
            intent = "SUMMARY";
            complexity = "MEDIUM";
        } else {
            path = RetrievalPath.HYBRID;
            intent = "FACTUAL";
            complexity = "SIMPLE";
        }

        List<String> domains = DOMAIN_DICTIONARY.stream()
                .filter(normalized::contains)
                .toList();
        List<String> subQueries = path == RetrievalPath.DEEP
                ? heuristicSubQueries(normalized) : List.of();
        return new QueryPlan(
                normalized, normalized, intent, complexity, domains, path,
                subQueries, path == RetrievalPath.DEEP
                ? ragProperties.getRetrieval().getMaxAgentIterations() : 1);
    }

    private List<String> heuristicSubQueries(String query) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (String part : query.split(
                "[，,；;？?]|以及|并且|同时|相比于|与|"
                        + "(?i:\\s+(?:and|while|whereas|versus)\\s+)")) {
            String trimmed = part.trim();
            if (trimmed.length() >= 3) {
                result.add(trimmed);
            }
        }
        if (result.size() < 2) {
            result.add(query);
            result.add(query + " 关键事实与依据");
        }
        return result.stream()
                .limit(ragProperties.getRetrieval().getMaxSubQueries())
                .toList();
    }

    private int countMatches(java.util.regex.Matcher matcher) {
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    private RetrievalPath parsePath(String value) {
        try {
            return RetrievalPath.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (Exception ignored) {
            return RetrievalPath.HYBRID;
        }
    }

    private List<String> stringList(JsonNode node, int limit) {
        Set<String> values = new LinkedHashSet<>();
        if (node.isArray()) {
            node.forEach(item -> {
                if (item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText().trim());
                }
            });
        }
        return values.stream().limit(limit).toList();
    }

    private String text(JsonNode node, String field, String fallback) {
        String value = node.path(field).asText();
        return value.isBlank() ? fallback : value;
    }
}
