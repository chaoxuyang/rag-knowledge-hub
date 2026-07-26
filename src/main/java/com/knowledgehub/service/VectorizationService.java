package com.knowledgehub.service;

import com.knowledgehub.client.EmbeddingClient;
import com.knowledgehub.model.DocumentVector;
import com.knowledgehub.entity.EsDocument;
import com.knowledgehub.repository.DocumentVectorRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.Arrays;
import java.util.stream.Collectors;

// 向量化服务类
@Service
public class VectorizationService {

    private static final Logger logger = LoggerFactory.getLogger(VectorizationService.class);

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private ElasticsearchService elasticsearchService;

    @Autowired
    private DocumentVectorRepository documentVectorRepository;

    @Value("${file.parsing.chunk-size:512}")
    private int fixedChunkSize;

    /**
     * 执行向量化操作
     * @param fileMd5 文件指纹
     * @param userId 上传用户ID
     * @param orgTag 组织标签
     * @param isPublic 是否公开
     */
    public void vectorize(String fileMd5, String userId, String orgTag, boolean isPublic) {
        try {
            logger.info("开始向量化文件，fileMd5: {}, userId: {}, orgTag: {}, isPublic: {}", 
                       fileMd5, userId, orgTag, isPublic);
                       
            // 获取文件分块内容
            List<DocumentVector> chunks = documentVectorRepository.findByFileMd5OrderByChunkId(fileMd5);
            if (chunks == null || chunks.isEmpty()) {
                logger.warn("未找到分块内容，fileMd5: {}", fileMd5);
                return;
            }

            // 提取文本内容
            List<String> texts = chunks.stream()
                    .map(DocumentVector::getTextContent)
                    .toList();

            // 调用外部模型生成向量
            List<float[]> vectors = embeddingClient.embed(texts);

            // 构建 Elasticsearch 文档并存储
            List<EsDocument> esDocuments = java.util.stream.IntStream.range(0, chunks.size())
                    .mapToObj(i -> toEsDocument(chunks.get(i), vectors.get(i),
                            userId, orgTag, isPublic))
                    .toList();

            // 平铺固定切片保留给简单 HYBRID 路径；分层语义切片供 TREE/DEEP 使用。
            String fullText = chunks.stream()
                    .map(DocumentVector::getTextContent)
                    .filter(value -> value != null && !value.isBlank())
                    .collect(Collectors.joining("\n"));
            List<String> fixedTexts = splitFixedChunks(fullText);
            List<float[]> fixedVectors = fixedTexts.isEmpty()
                    ? List.of() : embeddingClient.embed(fixedTexts);
            DocumentVector metadataTemplate = chunks.get(0);
            List<EsDocument> flatDocuments =
                    java.util.stream.IntStream.range(0, fixedTexts.size())
                            .mapToObj(i -> toFlatEsDocument(
                                    fileMd5, i + 1, fixedTexts.get(i),
                                    fixedVectors.get(i), metadataTemplate,
                                    userId, orgTag, isPublic))
                            .toList();

            // Kafka 重试时先清理两套索引，保证同一文件的 ES 文档幂等。
            elasticsearchService.deleteByFileMd5(fileMd5);
            elasticsearchService.bulkIndex(
                    ElasticsearchService.HIERARCHICAL_INDEX, esDocuments);
            elasticsearchService.bulkIndex(
                    ElasticsearchService.FLAT_INDEX, flatDocuments);

            logger.info("向量化完成，fileMd5={}, hierarchicalChunks={}, flatChunks={}",
                    fileMd5, esDocuments.size(), flatDocuments.size());
        } catch (Exception e) {
            logger.error("向量化失败，fileMd5: {}", fileMd5, e);
            throw new RuntimeException("向量化失败", e);
        }
    }
    

    private EsDocument toEsDocument(DocumentVector chunk, float[] vector,
                                    String userId, String orgTag, boolean isPublic) {
        EsDocument document = new EsDocument(
                UUID.randomUUID().toString(),
                chunk.getFileMd5(),
                chunk.getChunkId(),
                chunk.getTextContent(),
                vector,
                "text-embedding-v4",
                userId,
                orgTag,
                isPublic);
        document.setParentNodeId(chunk.getParentNodeId());
        document.setSectionTitle(chunk.getSectionTitle());
        document.setSectionPath(chunk.getSectionPath());
        document.setPageNumber(chunk.getPageNumber());
        document.setSectionSummary(chunk.getSectionSummary());
        document.setSemanticTags(csvToList(chunk.getSemanticTags()));
        document.setDocumentType(chunk.getDocumentType());
        document.setEntities(csvToList(chunk.getEntities()));
        return document;
    }

    private EsDocument toFlatEsDocument(
            String fileMd5, int chunkId, String text, float[] vector,
            DocumentVector metadataTemplate,
            String userId, String orgTag, boolean isPublic) {
        EsDocument document = new EsDocument(
                UUID.randomUUID().toString(),
                fileMd5,
                chunkId,
                text,
                vector,
                "text-embedding-v4",
                userId,
                orgTag,
                isPublic);
        document.setSemanticTags(csvToList(metadataTemplate.getSemanticTags()));
        document.setDocumentType(metadataTemplate.getDocumentType());
        document.setEntities(csvToList(metadataTemplate.getEntities()));
        return document;
    }

    private List<String> splitFixedChunks(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        int size = Math.max(128, fixedChunkSize);
        List<String> result = new ArrayList<>();
        for (int start = 0; start < text.length(); start += size) {
            String value = text.substring(
                    start, Math.min(text.length(), start + size)).trim();
            if (!value.isBlank()) {
                result.add(value);
            }
        }
        return result;
    }

    private List<String> csvToList(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split("[,，]"))
                .map(String::trim)
                .filter(item -> !item.isBlank())
                .distinct()
                .toList();
    }
}
