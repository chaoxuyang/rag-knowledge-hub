package com.knowledgehub.service;

import com.knowledgehub.config.RagProperties;
import com.knowledgehub.entity.SearchResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RrfFusionServiceTest {

    @Test
    void shouldPromoteDocumentRecalledByBothChannels() {
        RagProperties properties = new RagProperties();
        properties.getRetrieval().setRrfRankConstant(60);
        RrfFusionService service = new RrfFusionService(properties);

        SearchResult sharedSparse = result("a", 1, 12.0);
        SearchResult sparseOnly = result("b", 1, 11.0);
        SearchResult denseOnly = result("c", 1, 0.91);
        SearchResult sharedDense = result("a", 1, 0.88);

        List<SearchResult> fused = service.fuse(
                List.of(sharedSparse, sparseOnly),
                List.of(denseOnly, sharedDense));

        assertEquals("a", fused.get(0).getFileMd5());
        assertEquals("BM25+DENSE", fused.get(0).getRetrievalChannel());
        assertTrue(fused.get(0).getScore() > fused.get(1).getScore());
    }

    private SearchResult result(String md5, int chunkId, double score) {
        return new SearchResult(md5, chunkId, "text", score);
    }
}
