package com.knowledgehub.entity;

import com.knowledgehub.model.DocumentNodeType;

public record DocumentStructureView(
        String nodeId,
        String parentNodeId,
        DocumentNodeType nodeType,
        int orderIndex,
        String title,
        String path,
        Integer pageStart,
        Integer pageEnd,
        String summary,
        String documentType,
        String semanticTags,
        String entities) {
}
