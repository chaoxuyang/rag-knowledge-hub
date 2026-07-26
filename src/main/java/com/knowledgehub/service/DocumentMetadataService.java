package com.knowledgehub.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowledgehub.client.DeepSeekClient;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.model.DocumentNodeType;
import com.knowledgehub.model.DocumentStructureNode;
import com.knowledgehub.model.DocumentVector;
import com.knowledgehub.repository.DocumentStructureNodeRepository;
import com.knowledgehub.repository.DocumentVectorRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 入库阶段生成语义路由所需的文档类型、主题标签和关键实体。
 */
@Service
public class DocumentMetadataService {

    private static final Logger logger = LoggerFactory.getLogger(DocumentMetadataService.class);
    private static final Pattern TOKEN_PATTERN =
            Pattern.compile("[\\p{IsHan}]{2,8}|[A-Za-z][A-Za-z0-9_-]{2,30}");
    private static final Set<String> STOP_WORDS = Set.of(
            "这个", "一个", "以及", "进行", "可以", "相关", "通过", "其中",
            "对于", "内容", "文档", "问题", "系统", "使用", "实现", "支持");

    private final DocumentVectorRepository vectorRepository;
    private final DocumentStructureNodeRepository structureRepository;
    private final DeepSeekClient deepSeekClient;
    private final JsonResponseParser jsonParser;
    private final RagProperties ragProperties;

    public DocumentMetadataService(DocumentVectorRepository vectorRepository,
                                   DocumentStructureNodeRepository structureRepository,
                                   DeepSeekClient deepSeekClient,
                                   JsonResponseParser jsonParser,
                                   RagProperties ragProperties) {
        this.vectorRepository = vectorRepository;
        this.structureRepository = structureRepository;
        this.deepSeekClient = deepSeekClient;
        this.jsonParser = jsonParser;
        this.ragProperties = ragProperties;
    }

    public MetadataResult enrich(String fileMd5, String fileName) {
        List<DocumentVector> vectors = vectorRepository.findByFileMd5OrderByChunkId(fileMd5);
        if (vectors.isEmpty()) {
            return new MetadataResult(inferDocumentType(fileName), List.of(), List.of());
        }
        String source = vectors.stream()
                .map(DocumentVector::getTextContent)
                .collect(Collectors.joining("\n"));
        int limit = ragProperties.getMetadata().getMaxSourceChars();
        source = source.substring(0, Math.min(source.length(), limit));
        final String sourceSample = source;

        MetadataResult metadata = extractWithFallback(fileName, sourceSample);
        String tagCsv = String.join(",", metadata.semanticTags());
        String entityCsv = String.join(",", metadata.entities());
        vectors.forEach(vector -> {
            vector.setDocumentType(metadata.documentType());
            vector.setSemanticTags(tagCsv);
            vector.setEntities(entityCsv);
        });
        vectorRepository.saveAll(vectors);

        List<DocumentStructureNode> nodes = structureRepository.findByFileMd5OrderByOrderIndex(fileMd5);
        nodes.forEach(node -> {
            node.setDocumentType(metadata.documentType());
            node.setSemanticTags(tagCsv);
            node.setEntities(entityCsv);
            if (node.getNodeType() == DocumentNodeType.DOCUMENT) {
                node.setSummary(abbreviate(sourceSample, 500));
            }
        });
        structureRepository.saveAll(nodes);
        logger.info("语义元数据生成完成，fileMd5={}, type={}, tags={}, entities={}",
                fileMd5, metadata.documentType(), metadata.semanticTags(), metadata.entities());
        return metadata;
    }

    private MetadataResult extractWithFallback(String fileName, String source) {
        if (ragProperties.getMetadata().isLlmEnabled() && deepSeekClient.isConfigured()) {
            try {
                String output = deepSeekClient.complete(
                        "你是企业知识库文档分类器。只输出合法 JSON，不要解释。",
                        """
                        阅读文档片段，输出：
                        {"documentType":"文档类型","semanticTags":["2到6个知识域标签"],
                         "entities":["最多10个关键人名、组织、产品或术语"]}
                        文件名：%s
                        文档片段：
                        %s
                        """.formatted(fileName, source));
                JsonNode node = jsonParser.parse(output);
                return new MetadataResult(
                        text(node, "documentType", inferDocumentType(fileName)),
                        stringList(node.path("semanticTags"), 6),
                        stringList(node.path("entities"), 10));
            } catch (Exception e) {
                logger.warn("LLM 元数据抽取失败，使用本地规则: {}", e.getMessage());
            }
        }
        List<String> keywords = topKeywords(source, 8);
        return new MetadataResult(
                inferDocumentType(fileName),
                keywords.subList(0, Math.min(5, keywords.size())),
                keywords);
    }

    private List<String> topKeywords(String source, int limit) {
        Matcher matcher = TOKEN_PATTERN.matcher(source);
        List<String> candidates = new ArrayList<>();
        while (matcher.find()) {
            String token = matcher.group().toLowerCase(Locale.ROOT);
            if (!STOP_WORDS.contains(token)) {
                candidates.add(token);
            }
        }
        Map<String, Long> counts = candidates.stream()
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry::getKey))
                .limit(limit)
                .map(Map.Entry::getKey)
                .toList();
    }

    private String inferDocumentType(String fileName) {
        if (fileName == null || !fileName.contains(".")) {
            return "通用文档";
        }
        String extension = fileName.substring(fileName.lastIndexOf('.') + 1)
                .toLowerCase(Locale.ROOT);
        return switch (extension) {
            case "pdf" -> "PDF文档";
            case "doc", "docx" -> "Word文档";
            case "ppt", "pptx" -> "演示文稿";
            case "xls", "xlsx", "csv" -> "表格";
            case "md" -> "Markdown文档";
            case "txt" -> "文本";
            default -> extension.toUpperCase(Locale.ROOT) + "文档";
        };
    }

    private List<String> stringList(JsonNode node, int limit) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        if (node.isArray()) {
            node.forEach(item -> {
                if (item.isTextual() && !item.asText().isBlank()) {
                    values.add(item.asText().trim());
                }
            });
        } else if (node.isTextual()) {
            Arrays.stream(node.asText().split("[,，]"))
                    .map(String::trim).filter(value -> !value.isBlank()).forEach(values::add);
        }
        return values.stream().limit(limit).toList();
    }

    private String text(JsonNode node, String field, String fallback) {
        String value = node.path(field).asText();
        return value.isBlank() ? fallback : value;
    }

    private String abbreviate(String text, int length) {
        String normalized = text.replaceAll("\\s+", " ").trim();
        return normalized.substring(0, Math.min(normalized.length(), length));
    }

    public record MetadataResult(
            String documentType, List<String> semanticTags, List<String> entities) {
    }
}
