package com.knowledgehub.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.entity.SearchResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 对接 BGE/Jina 等 Cross-Encoder rerank 服务。未配置或服务异常时保留 RRF 排名。
 */
@Service
public class CrossEncoderReranker {

    private static final Logger logger = LoggerFactory.getLogger(CrossEncoderReranker.class);
    private final RagProperties ragProperties;
    private final WebClient webClient;

    public CrossEncoderReranker(RagProperties ragProperties) {
        this.ragProperties = ragProperties;
        WebClient.Builder builder = WebClient.builder();
        String apiKey = ragProperties.getReranker().getApiKey();
        if (apiKey != null && !apiKey.isBlank()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
        }
        this.webClient = builder.build();
    }

    public List<SearchResult> rerank(String query, List<SearchResult> candidates, int topK) {
        if (candidates.isEmpty()) {
            return List.of();
        }
        if (!isEnabled()) {
            return candidates.stream().limit(topK).toList();
        }
        try {
            Map<String, Object> request = buildRequest(query, candidates, topK);
            JsonNode response = webClient.post()
                    .uri(ragProperties.getReranker().getUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(request)
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block(Duration.ofSeconds(30));
            return parseResponse(response, candidates, topK);
        } catch (Exception e) {
            logger.warn("Cross-Encoder 重排失败，保留 RRF 排名: {}", e.getMessage());
            return candidates.stream().limit(topK).toList();
        }
    }

    private boolean isEnabled() {
        return ragProperties.getReranker().isEnabled()
                && ragProperties.getReranker().getUrl() != null
                && !ragProperties.getReranker().getUrl().isBlank();
    }

    private Map<String, Object> buildRequest(String query,
                                             List<SearchResult> candidates,
                                             int requestedTopK) {
        List<String> documents = candidates.stream()
                .map(SearchResult::getTextContent).toList();
        Map<String, Object> request = new HashMap<>();
        request.put("query", query);
        if ("tei".equalsIgnoreCase(ragProperties.getReranker().getProvider())) {
            request.put("texts", documents);
            request.put("return_text", false);
        } else {
            request.put("model", ragProperties.getReranker().getModel());
            request.put("documents", documents);
            request.put("top_n", Math.min(
                    Math.max(ragProperties.getReranker().getTopN(), requestedTopK),
                    documents.size()));
            request.put("return_documents", false);
        }
        return request;
    }

    private List<SearchResult> parseResponse(JsonNode response,
                                             List<SearchResult> candidates,
                                             int topK) {
        if (response == null) {
            throw new IllegalArgumentException("reranker 返回空响应");
        }
        JsonNode values = response.isArray() ? response : response.path("results");
        if (!values.isArray()) {
            throw new IllegalArgumentException("reranker 响应缺少 results 数组");
        }
        List<SearchResult> ranked = new ArrayList<>();
        values.forEach(item -> {
            int index = item.path("index").asInt(-1);
            if (index >= 0 && index < candidates.size()) {
                SearchResult candidate = candidates.get(index);
                double score = item.has("relevance_score")
                        ? item.path("relevance_score").asDouble()
                        : item.path("score").asDouble();
                candidate.setScore(score);
                candidate.setRetrievalChannel(
                        candidate.getRetrievalChannel() + "+CROSS_ENCODER");
                ranked.add(candidate);
            }
        });
        ranked.sort(Comparator.comparing(SearchResult::getScore).reversed());
        if (ranked.isEmpty()) {
            return candidates.stream().limit(topK).toList();
        }
        return ranked.stream().limit(topK).toList();
    }
}
