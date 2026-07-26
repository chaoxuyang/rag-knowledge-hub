package com.knowledgehub.model;

import jakarta.persistence.*;
import lombok.Data;

/**
 * 文档向量实体类
 * 用于存储可检索的叶子分块及其在“文档-章节-分块”树中的位置。
 */
@Data
@Entity
@Table(name = "document_vectors",
        indexes = {
                @Index(name = "idx_document_vector_file", columnList = "file_md5"),
                @Index(name = "idx_document_vector_parent", columnList = "file_md5,parent_node_id")
        })
public class DocumentVector {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long vectorId;

    @Column(name = "file_md5", nullable = false, length = 32)
    private String fileMd5;

    @Column(name = "chunk_id", nullable = false)
    private Integer chunkId;

    @Lob
    private String textContent;

    /**
     * 父章节节点 ID，例如 section-3。
     */
    @Column(name = "parent_node_id", length = 64)
    private String parentNodeId;

    @Column(name = "section_title", length = 255)
    private String sectionTitle;

    @Column(name = "section_path", length = 1000)
    private String sectionPath;

    @Column(name = "page_number")
    private Integer pageNumber;

    @Column(name = "section_summary", length = 1000)
    private String sectionSummary;

    /**
     * 逗号分隔的语义标签和实体；ES 中会转换为 keyword 数组。
     */
    @Column(name = "semantic_tags", length = 1000)
    private String semanticTags;

    @Column(name = "document_type", length = 100)
    private String documentType;

    @Column(length = 2000)
    private String entities;

    @Column(name = "model_version", length = 32)
    private String modelVersion;
    
    /**
     * 上传用户ID
     */
    @Column(nullable = false, name = "user_id", length = 64)
    private String userId;
    
    /**
     * 文件所属组织标签
     */
    @Column(name = "org_tag", length = 50)
    private String orgTag;
    
    /**
     * 文件是否公开
     */
    @Column(name = "is_public", nullable = false)
    private boolean isPublic = false;
}
