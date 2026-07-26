package com.knowledgehub.service;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.knowledgehub.client.EmbeddingClient;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.entity.SearchResult;
import com.knowledgehub.repository.DocumentVectorRepository;
import com.knowledgehub.repository.FileUploadRepository;
import com.knowledgehub.repository.UserRepository;
import com.knowledgehub.retrieval.RetrievalPath;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HybridSearchServiceAdaptiveTest {

    @Test
    void deepRerankPrioritizesDifferentDocuments() {
        CrossEncoderReranker reranker = mock(CrossEncoderReranker.class);
        when(reranker.rerank(eq("query"), anyList(), anyInt()))
                .thenAnswer(invocation -> invocation.getArgument(1));
        HybridSearchService service = new HybridSearchService(
                mock(ElasticsearchClient.class),
                mock(EmbeddingClient.class),
                mock(UserRepository.class),
                mock(OrgTagCacheService.class),
                mock(FileUploadRepository.class),
                mock(DocumentVectorRepository.class),
                mock(RrfFusionService.class),
                reranker,
                new RagProperties());

        List<SearchResult> candidates = List.of(
                result("a", 1, 10),
                result("a", 2, 9),
                result("b", 1, 8),
                result("c", 1, 7),
                result("d", 1, 6),
                result("e", 1, 5));

        List<SearchResult> selected = service.rerank(
                "query", candidates, 5, RetrievalPath.DEEP);

        assertEquals(List.of("a", "b", "c", "d", "e"),
                selected.stream().map(SearchResult::getFileMd5).toList());
    }

    private SearchResult result(String fileMd5, int chunkId, double score) {
        return new SearchResult(fileMd5, chunkId, "text", score);
    }
}
