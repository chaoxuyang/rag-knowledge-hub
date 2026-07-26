package com.knowledgehub.service;

import com.knowledgehub.config.RagProperties;
import com.knowledgehub.entity.SearchResult;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reciprocal Rank Fusion。只使用各召回通道的名次，避免 BM25 与向量分数不可比。
 */
@Service
public class RrfFusionService {

    private final RagProperties ragProperties;

    public RrfFusionService(RagProperties ragProperties) {
        this.ragProperties = ragProperties;
    }

    public List<SearchResult> fuse(List<SearchResult> sparse, List<SearchResult> dense) {
        Map<String, SearchResult> documents = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        addRanking("BM25", sparse, documents, scores);
        addRanking("DENSE", dense, documents, scores);

        List<SearchResult> fused = new ArrayList<>(documents.values());
        fused.forEach(item -> item.setScore(scores.get(key(item))));
        fused.sort(Comparator.comparing(SearchResult::getScore).reversed());
        return fused;
    }

    private void addRanking(String channel, List<SearchResult> ranking,
                            Map<String, SearchResult> documents,
                            Map<String, Double> scores) {
        int rankConstant = ragProperties.getRetrieval().getRrfRankConstant();
        for (int i = 0; i < ranking.size(); i++) {
            SearchResult item = ranking.get(i);
            String key = key(item);
            SearchResult existing = documents.putIfAbsent(key, item);
            SearchResult selected = existing == null ? item : existing;
            selected.setRetrievalChannel(mergeChannels(selected.getRetrievalChannel(), channel));
            scores.merge(key, 1.0d / (rankConstant + i + 1), Double::sum);
        }
    }

    private String key(SearchResult result) {
        return result.getFileMd5() + ":" + result.getChunkId();
    }

    private String mergeChannels(String existing, String channel) {
        if (existing == null || existing.isBlank()) {
            return channel;
        }
        return existing.contains(channel) ? existing : existing + "+" + channel;
    }
}
