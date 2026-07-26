package com.knowledgehub.service;

import com.knowledgehub.client.DeepSeekClient;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.entity.SearchResult;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EvidenceGraderServiceTest {

    @Test
    void detectsMissingCrossDocumentEvidence() {
        DeepSeekClient client = mock(DeepSeekClient.class);
        when(client.isConfigured()).thenReturn(false);
        EvidenceGraderService grader = new EvidenceGraderService(
                client, mock(JsonResponseParser.class), new RagProperties());
        List<SearchResult> evidence = List.of(
                new SearchResult("doc-a", 1, "A合同付款期限为30日", 0.9));

        var assessment = grader.assess(
                "比较A合同与B合同的付款期限差异", evidence, true);

        assertFalse(assessment.sufficient());
        assertFalse(assessment.missingAspects().isEmpty());
    }

    @Test
    void acceptsCoveredEvidenceFromTwoDocuments() {
        DeepSeekClient client = mock(DeepSeekClient.class);
        when(client.isConfigured()).thenReturn(false);
        RagProperties properties = new RagProperties();
        properties.getRetrieval().setEvidenceThreshold(0.5);
        EvidenceGraderService grader = new EvidenceGraderService(
                client, mock(JsonResponseParser.class), properties);

        var assessment = grader.assess(
                "比较合同付款差异",
                List.of(
                        new SearchResult("doc-a", 1, "合同A付款为30日", 0.9),
                        new SearchResult("doc-b", 1, "合同B付款为60日，存在差异", 0.8),
                        new SearchResult("doc-b", 2, "两份合同付款条件比较", 0.7),
                        new SearchResult("doc-a", 2, "付款条款", 0.6)),
                true);

        assertTrue(assessment.sufficient());
    }
}
