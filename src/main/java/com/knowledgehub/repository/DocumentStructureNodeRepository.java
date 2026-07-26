package com.knowledgehub.repository;

import com.knowledgehub.model.DocumentNodeType;
import com.knowledgehub.model.DocumentStructureNode;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

public interface DocumentStructureNodeRepository extends JpaRepository<DocumentStructureNode, Long> {

    List<DocumentStructureNode> findByFileMd5OrderByOrderIndex(String fileMd5);

    List<DocumentStructureNode> findByFileMd5AndParentNodeIdOrderByOrderIndex(
            String fileMd5, String parentNodeId);

    List<DocumentStructureNode> findByFileMd5AndNodeTypeOrderByOrderIndex(
            String fileMd5, DocumentNodeType nodeType);

    Optional<DocumentStructureNode> findByFileMd5AndNodeId(String fileMd5, String nodeId);

    @Transactional
    void deleteByFileMd5(String fileMd5);
}
