package com.knowledgehub.service;

import com.knowledgehub.client.DeepSeekClient;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.retrieval.RetrievalPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class QueryPlannerServiceTest {

    private QueryPlannerService planner;

    @BeforeEach
    void setUp() {
        DeepSeekClient client = mock(DeepSeekClient.class);
        when(client.isConfigured()).thenReturn(false);
        planner = new QueryPlannerService(
                client, mock(JsonResponseParser.class), new RagProperties());
    }

    @Test
    void routesFactQuestionToHybrid() {
        assertEquals(RetrievalPath.HYBRID,
                planner.plan("公司的报销上限是多少？").retrievalPath());
    }

    @Test
    void routesSectionSummaryToTree() {
        assertEquals(RetrievalPath.TREE,
                planner.plan("总结制度文档第三章的主要内容").retrievalPath());
    }

    @Test
    void routesComparisonToDeepAndProducesSubQueries() {
        var plan = planner.plan("比较A合同与B合同的付款条件和违约责任差异");
        assertEquals(RetrievalPath.DEEP, plan.retrievalPath());
        assertFalse(plan.subQueries().isEmpty());
    }

    @Test
    void routesEnglishMultiPartQuestionToDeep() {
        var plan = planner.plan(
                "What caused the throttling, what exception was applied, "
                        + "and how do we verify the SLO?");
        assertEquals(RetrievalPath.DEEP, plan.retrievalPath());
        assertFalse(plan.subQueries().isEmpty());
    }

    @Test
    void routesEnglishSameDocumentQuestionToTree() {
        assertEquals(RetrievalPath.TREE,
                planner.plan(
                        "In the meeting notes, who attended and when was "
                                + "the follow-up scheduled?")
                        .retrievalPath());
    }
}
