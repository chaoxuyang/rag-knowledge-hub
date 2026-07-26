package com.knowledgehub.retrieval;

import java.util.List;

public record EvidenceAssessment(
        boolean sufficient,
        double confidence,
        String reason,
        List<String> missingAspects,
        List<String> gapQueries) {

    public EvidenceAssessment {
        missingAspects = missingAspects == null ? List.of() : List.copyOf(missingAspects);
        gapQueries = gapQueries == null ? List.of() : List.copyOf(gapQueries);
    }
}
