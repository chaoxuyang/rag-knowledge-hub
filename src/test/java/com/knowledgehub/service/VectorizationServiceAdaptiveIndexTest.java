package com.knowledgehub.service;

import com.knowledgehub.client.EmbeddingClient;
import com.knowledgehub.entity.EsDocument;
import com.knowledgehub.model.DocumentVector;
import com.knowledgehub.repository.DocumentVectorRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VectorizationServiceAdaptiveIndexTest {

    @Test
    void writesHierarchicalAndFlatIndexesFromOneDocument() {
        EmbeddingClient embeddingClient = mock(EmbeddingClient.class);
        ElasticsearchService elasticsearchService =
                mock(ElasticsearchService.class);
        DocumentVectorRepository repository =
                mock(DocumentVectorRepository.class);
        VectorizationService service = new VectorizationService();
        ReflectionTestUtils.setField(service, "embeddingClient", embeddingClient);
        ReflectionTestUtils.setField(
                service, "elasticsearchService", elasticsearchService);
        ReflectionTestUtils.setField(
                service, "documentVectorRepository", repository);
        ReflectionTestUtils.setField(service, "fixedChunkSize", 128);

        DocumentVector first = chunk(1, "A".repeat(250));
        first.setSemanticTags("runtime,latency");
        first.setDocumentType("runbook");
        first.setEntities("Runtime 1.22");
        DocumentVector second = chunk(2, "B".repeat(150));
        when(repository.findByFileMd5OrderByChunkId("doc-md5"))
                .thenReturn(List.of(first, second));
        when(embeddingClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> values = invocation.getArgument(0);
            List<float[]> vectors = new ArrayList<>();
            values.forEach(ignored -> vectors.add(new float[]{1.0f, 0.0f}));
            return vectors;
        });

        service.vectorize("doc-md5", "7", "BENCHMARK_PUBLIC", true);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EsDocument>> hierarchical =
                ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EsDocument>> flat =
                ArgumentCaptor.forClass(List.class);
        verify(elasticsearchService).deleteByFileMd5("doc-md5");
        verify(elasticsearchService).bulkIndex(
                eq(ElasticsearchService.HIERARCHICAL_INDEX),
                hierarchical.capture());
        verify(elasticsearchService).bulkIndex(
                eq(ElasticsearchService.FLAT_INDEX), flat.capture());

        assertEquals(2, hierarchical.getValue().size());
        assertEquals(4, flat.getValue().size());
        assertEquals(List.of("runtime", "latency"),
                flat.getValue().get(0).getSemanticTags());
        assertEquals("runbook", flat.getValue().get(0).getDocumentType());
        assertEquals("7", flat.getValue().get(0).getUserId());
        assertEquals("BENCHMARK_PUBLIC", flat.getValue().get(0).getOrgTag());
        assertTrue(flat.getValue().get(0).isPublic());
    }

    private DocumentVector chunk(int chunkId, String text) {
        DocumentVector chunk = new DocumentVector();
        chunk.setFileMd5("doc-md5");
        chunk.setChunkId(chunkId);
        chunk.setTextContent(text);
        chunk.setUserId("7");
        chunk.setOrgTag("BENCHMARK_PUBLIC");
        chunk.setPublic(true);
        return chunk;
    }
}
