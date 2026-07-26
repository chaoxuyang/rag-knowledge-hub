package com.knowledgehub.service;

import com.hankcs.hanlp.seg.common.Term;
import com.hankcs.hanlp.tokenizer.StandardTokenizer;
import com.knowledgehub.config.RagProperties;
import com.knowledgehub.model.DocumentNodeType;
import com.knowledgehub.model.DocumentStructureNode;
import com.knowledgehub.model.DocumentVector;
import com.knowledgehub.repository.DocumentStructureNodeRepository;
import com.knowledgehub.repository.DocumentVectorRepository;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.xml.sax.SAXException;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 流式解析文档，同时建立“文档-章节-分块”三级结构索引。
 */
@Service
public class ParseService {

    private static final Logger logger = LoggerFactory.getLogger(ParseService.class);

    private final DocumentVectorRepository documentVectorRepository;
    private final DocumentStructureNodeRepository structureNodeRepository;
    private final HierarchicalChunkingService hierarchicalChunkingService;
    private final RagProperties ragProperties;

    @Value("${file.parsing.chunk-size}")
    private int chunkSize;

    @Value("${file.parsing.parent-chunk-size:1048576}")
    private int parentChunkSize;

    @Value("${file.parsing.buffer-size:8192}")
    private int bufferSize;

    @Value("${file.parsing.max-memory-threshold:0.8}")
    private double maxMemoryThreshold;

    public ParseService(DocumentVectorRepository documentVectorRepository,
                        DocumentStructureNodeRepository structureNodeRepository,
                        HierarchicalChunkingService hierarchicalChunkingService,
                        RagProperties ragProperties) {
        this.documentVectorRepository = documentVectorRepository;
        this.structureNodeRepository = structureNodeRepository;
        this.hierarchicalChunkingService = hierarchicalChunkingService;
        this.ragProperties = ragProperties;
    }

    public void parseAndSave(String fileMd5, InputStream fileStream, String fileName,
                             String userId, String orgTag, boolean isPublic)
            throws IOException, TikaException {
        logger.info("开始建立分层文档索引，fileMd5={}, fileName={}", fileMd5, fileName);
        checkMemoryThreshold();

        // Kafka 重试时保持幂等，避免重复 chunk 和重复结构节点。
        documentVectorRepository.deleteByFileMd5(fileMd5);
        structureNodeRepository.deleteByFileMd5(fileMd5);
        structureNodeRepository.save(createRootNode(
                fileMd5, fileName, userId, orgTag, isPublic));

        try (BufferedInputStream bufferedStream = new BufferedInputStream(fileStream, bufferSize)) {
            StreamingContentHandler handler = new StreamingContentHandler(
                    fileMd5, fileName, userId, orgTag, isPublic);
            AutoDetectParser parser = new AutoDetectParser();
            parser.parse(bufferedStream, handler, new Metadata(), new ParseContext());
            logger.info("分层解析完成，fileMd5={}, sections={}, chunks={}",
                    fileMd5, handler.savedSectionCount, handler.savedChunkCount);
        } catch (SAXException e) {
            throw new TikaException("文档解析失败: " + fileMd5, e);
        }
    }

    public void parseAndSave(String fileMd5, InputStream fileStream,
                             String userId, String orgTag, boolean isPublic)
            throws IOException, TikaException {
        parseAndSave(fileMd5, fileStream, fileMd5, userId, orgTag, isPublic);
    }

    public void parseAndSave(String fileMd5, InputStream fileStream)
            throws IOException, TikaException {
        parseAndSave(fileMd5, fileStream, fileMd5, "unknown", "DEFAULT", false);
    }

    private DocumentStructureNode createRootNode(String fileMd5, String fileName,
                                                  String userId, String orgTag,
                                                  boolean isPublic) {
        DocumentStructureNode root = new DocumentStructureNode();
        root.setFileMd5(fileMd5);
        root.setNodeId("document");
        root.setNodeType(DocumentNodeType.DOCUMENT);
        root.setOrderIndex(0);
        root.setTitle(fileName == null || fileName.isBlank() ? fileMd5 : fileName);
        root.setPath(root.getTitle());
        root.setPageStart(1);
        root.setPageEnd(1);
        root.setUserId(userId);
        root.setOrgTag(orgTag);
        root.setPublic(isPublic);
        return root;
    }

    private class StreamingContentHandler extends BodyContentHandler {
        private final StringBuilder buffer = new StringBuilder();
        private final String fileMd5;
        private final String fileName;
        private final String userId;
        private final String orgTag;
        private final boolean isPublic;
        private int savedChunkCount;
        private int savedSectionCount;
        private int currentPage = 1;
        private int nodeOrder = 1;

        private StreamingContentHandler(String fileMd5, String fileName, String userId,
                                        String orgTag, boolean isPublic) {
            super(-1);
            this.fileMd5 = fileMd5;
            this.fileName = fileName;
            this.userId = userId;
            this.orgTag = orgTag;
            this.isPublic = isPublic;
        }

        @Override
        public void characters(char[] ch, int start, int length) {
            buffer.append(ch, start, length);
            if (buffer.length() >= parentChunkSize) {
                processBufferedText();
            }
        }

        @Override
        public void endDocument() {
            if (!buffer.isEmpty()) {
                processBufferedText();
            }
        }

        private void processBufferedText() {
            List<HierarchicalChunkingService.SectionDraft> sections =
                    hierarchicalChunkingService.splitIntoSections(buffer.toString(), currentPage);
            for (HierarchicalChunkingService.SectionDraft section : sections) {
                saveSection(section);
                currentPage = Math.max(currentPage, section.pageEnd());
            }
            buffer.setLength(0);
        }

        private void saveSection(HierarchicalChunkingService.SectionDraft section) {
            savedSectionCount++;
            String sectionNodeId = "section-" + savedSectionCount;
            String sectionPath = fileName + " / " + section.title();
            String summary = abbreviate(section.content(),
                    ragProperties.getHierarchy().getSummaryMaxChars());

            DocumentStructureNode sectionNode = new DocumentStructureNode();
            sectionNode.setFileMd5(fileMd5);
            sectionNode.setNodeId(sectionNodeId);
            sectionNode.setParentNodeId("document");
            sectionNode.setNodeType(DocumentNodeType.SECTION);
            sectionNode.setOrderIndex(nodeOrder++);
            sectionNode.setTitle(section.title());
            sectionNode.setPath(sectionPath);
            sectionNode.setPageStart(section.pageStart());
            sectionNode.setPageEnd(section.pageEnd());
            sectionNode.setSummary(summary);
            sectionNode.setTextContent(section.content());
            copyPermission(sectionNode);
            structureNodeRepository.save(sectionNode);

            List<String> chunks = splitTextIntoChunksWithSemantics(section.content(), chunkSize);
            List<DocumentVector> vectorRows = new ArrayList<>(chunks.size());
            List<DocumentStructureNode> chunkNodes = new ArrayList<>(chunks.size());
            for (String chunk : chunks) {
                savedChunkCount++;
                String chunkNodeId = "chunk-" + savedChunkCount;

                DocumentVector vector = new DocumentVector();
                vector.setFileMd5(fileMd5);
                vector.setChunkId(savedChunkCount);
                vector.setTextContent(chunk);
                vector.setParentNodeId(sectionNodeId);
                vector.setSectionTitle(section.title());
                vector.setSectionPath(sectionPath);
                vector.setPageNumber(section.pageStart());
                vector.setSectionSummary(summary);
                vector.setUserId(userId);
                vector.setOrgTag(orgTag);
                vector.setPublic(isPublic);
                vectorRows.add(vector);

                DocumentStructureNode chunkNode = new DocumentStructureNode();
                chunkNode.setFileMd5(fileMd5);
                chunkNode.setNodeId(chunkNodeId);
                chunkNode.setParentNodeId(sectionNodeId);
                chunkNode.setNodeType(DocumentNodeType.CHUNK);
                chunkNode.setOrderIndex(nodeOrder++);
                chunkNode.setTitle(section.title() + " #" + savedChunkCount);
                chunkNode.setPath(sectionPath + " / #" + savedChunkCount);
                chunkNode.setPageStart(section.pageStart());
                chunkNode.setPageEnd(section.pageEnd());
                chunkNode.setTextContent(chunk);
                copyPermission(chunkNode);
                chunkNodes.add(chunkNode);
            }
            documentVectorRepository.saveAll(vectorRows);
            structureNodeRepository.saveAll(chunkNodes);
        }

        private void copyPermission(DocumentStructureNode node) {
            node.setUserId(userId);
            node.setOrgTag(orgTag);
            node.setPublic(isPublic);
        }
    }

    List<String> splitTextIntoChunksWithSemantics(String text, int maxChunkSize) {
        List<String> chunks = new ArrayList<>();
        String[] paragraphs = text.split("\\n\\s*\\n|\\n");
        StringBuilder current = new StringBuilder();
        for (String paragraph : paragraphs) {
            String value = paragraph.trim();
            if (value.isEmpty()) {
                continue;
            }
            if (value.length() > maxChunkSize) {
                flush(chunks, current);
                chunks.addAll(splitLongParagraph(value, maxChunkSize));
            } else if (!current.isEmpty()
                    && current.length() + value.length() + 1 > maxChunkSize) {
                flush(chunks, current);
                current.append(value);
            } else {
                if (!current.isEmpty()) {
                    current.append('\n');
                }
                current.append(value);
            }
        }
        flush(chunks, current);
        return chunks;
    }

    private List<String> splitLongParagraph(String paragraph, int maxChunkSize) {
        List<String> chunks = new ArrayList<>();
        String[] sentences = paragraph.split("(?<=[。！？；])|(?<=[.!?;])\\s+");
        StringBuilder current = new StringBuilder();
        for (String sentence : sentences) {
            if (!current.isEmpty() && current.length() + sentence.length() > maxChunkSize) {
                flush(chunks, current);
            }
            if (sentence.length() > maxChunkSize) {
                flush(chunks, current);
                chunks.addAll(splitLongSentence(sentence, maxChunkSize));
            } else {
                current.append(sentence);
            }
        }
        flush(chunks, current);
        return chunks;
    }

    private List<String> splitLongSentence(String sentence, int maxChunkSize) {
        try {
            List<String> chunks = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            for (Term term : StandardTokenizer.segment(sentence)) {
                if (!current.isEmpty() && current.length() + term.word.length() > maxChunkSize) {
                    flush(chunks, current);
                }
                current.append(term.word);
            }
            flush(chunks, current);
            return chunks;
        } catch (Exception ignored) {
            List<String> chunks = new ArrayList<>();
            for (int start = 0; start < sentence.length(); start += maxChunkSize) {
                chunks.add(sentence.substring(start, Math.min(sentence.length(), start + maxChunkSize)));
            }
            return chunks;
        }
    }

    private void flush(List<String> chunks, StringBuilder current) {
        if (!current.isEmpty()) {
            chunks.add(current.toString().trim());
            current.setLength(0);
        }
    }

    private String abbreviate(String text, int maxChars) {
        String normalized = text.replaceAll("\\s+", " ").trim();
        return normalized.length() <= maxChars
                ? normalized
                : normalized.substring(0, maxChars) + "…";
    }

    private void checkMemoryThreshold() {
        Runtime runtime = Runtime.getRuntime();
        long used = runtime.totalMemory() - runtime.freeMemory();
        double usage = (double) used / runtime.maxMemory();
        if (usage > maxMemoryThreshold) {
            throw new IllegalStateException(
                    "内存使用率超过解析阈值: " + String.format("%.2f%%", usage * 100));
        }
    }
}
