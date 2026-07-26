package com.knowledgehub.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Lob;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Data;

/**
 * 文档结构树节点。它与向量表分离，避免为了浏览章节结构而加载高维向量。
 */
@Data
@Entity
@Table(name = "document_structure_nodes",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_document_node", columnNames = {"file_md5", "node_id"}),
        indexes = {
                @Index(name = "idx_document_node_parent", columnList = "file_md5,parent_node_id"),
                @Index(name = "idx_document_node_type", columnList = "file_md5,node_type")
        })
public class DocumentStructureNode {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "file_md5", nullable = false, length = 32)
    private String fileMd5;

    @Column(name = "node_id", nullable = false, length = 64)
    private String nodeId;

    @Column(name = "parent_node_id", length = 64)
    private String parentNodeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "node_type", nullable = false, length = 16)
    private DocumentNodeType nodeType;

    @Column(name = "order_index", nullable = false)
    private Integer orderIndex;

    @Column(length = 255)
    private String title;

    @Column(length = 1000)
    private String path;

    @Column(name = "page_start")
    private Integer pageStart;

    @Column(name = "page_end")
    private Integer pageEnd;

    @Column(length = 1000)
    private String summary;

    @Lob
    private String textContent;

    @Column(name = "semantic_tags", length = 1000)
    private String semanticTags;

    @Column(name = "document_type", length = 100)
    private String documentType;

    @Column(length = 2000)
    private String entities;

    @Column(nullable = false, length = 64)
    private String userId;

    @Column(length = 50)
    private String orgTag;

    @Column(name = "is_public", nullable = false)
    private boolean isPublic;
}
