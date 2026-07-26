package com.knowledgehub.controller;

import com.knowledgehub.evaluation.RagEvaluationCase;
import com.knowledgehub.evaluation.RagEvaluationReport;
import com.knowledgehub.service.RagEvaluationService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/v1/admin/rag-evaluation")
public class RagEvaluationController {

    private final RagEvaluationService ragEvaluationService;

    public RagEvaluationController(RagEvaluationService ragEvaluationService) {
        this.ragEvaluationService = ragEvaluationService;
    }

    @PostMapping
    public RagEvaluationReport evaluate(
            @Valid @RequestBody List<RagEvaluationCase> cases) {
        return ragEvaluationService.evaluate(cases);
    }
}
