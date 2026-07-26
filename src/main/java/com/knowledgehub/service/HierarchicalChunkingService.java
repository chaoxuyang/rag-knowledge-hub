package com.knowledgehub.service;

import com.knowledgehub.config.RagProperties;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 将解析后的正文切成章节。标题优先来自 Markdown/Tika 输出的显式标题，
 * 否则使用中文章节号、数字标题等规则；超长章节按段落安全截断。
 */
@Service
public class HierarchicalChunkingService {

    private static final Pattern HEADING_PATTERN = Pattern.compile(
            "^(?:#{1,6}\\s+.+|第[一二三四五六七八九十百千万0-9]+[章节篇部卷].*|"
                    + "\\d+(?:\\.\\d+){0,4}[、.\\s]+\\S.+|[一二三四五六七八九十]+、\\S.+)$");

    private final RagProperties ragProperties;

    public HierarchicalChunkingService(RagProperties ragProperties) {
        this.ragProperties = ragProperties;
    }

    public List<SectionDraft> splitIntoSections(String text, int startingPage) {
        if (text == null || text.isBlank()) {
            return List.of();
        }

        int maxChars = ragProperties.getHierarchy().getSectionMaxChars();
        List<SectionDraft> sections = new ArrayList<>();
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\\n", -1);
        String currentTitle = "正文";
        StringBuilder body = new StringBuilder();
        int page = Math.max(1, startingPage);
        int sectionStartPage = page;

        for (String rawLine : lines) {
            int pageBreaks = count(rawLine, '\f');
            String line = rawLine.replace('\f', ' ').trim();

            if (isHeading(line)) {
                flushSection(sections, currentTitle, body, sectionStartPage, page, maxChars);
                currentTitle = cleanHeading(line);
                body = new StringBuilder();
                sectionStartPage = page;
            } else {
                if (!line.isEmpty()) {
                    if (!body.isEmpty()) {
                        body.append("\n");
                    }
                    body.append(line);
                }
                if (body.length() >= maxChars) {
                    flushSection(sections, currentTitle, body, sectionStartPage, page, maxChars);
                    body = new StringBuilder();
                    sectionStartPage = page;
                }
            }
            page += pageBreaks;
        }
        flushSection(sections, currentTitle, body, sectionStartPage, page, maxChars);
        return sections;
    }

    private void flushSection(List<SectionDraft> target, String title,
                              StringBuilder body, int pageStart, int pageEnd, int maxChars) {
        String content = body.toString().trim();
        if (content.isEmpty()) {
            return;
        }
        if (content.length() <= maxChars) {
            target.add(new SectionDraft(title, content, pageStart, Math.max(pageStart, pageEnd)));
            return;
        }

        String[] paragraphs = content.split("\\n+");
        StringBuilder part = new StringBuilder();
        int partNumber = 1;
        for (String paragraph : paragraphs) {
            if (!part.isEmpty() && part.length() + paragraph.length() + 1 > maxChars) {
                target.add(new SectionDraft(
                        partNumber == 1 ? title : title + "（续" + partNumber + "）",
                        part.toString(), pageStart, Math.max(pageStart, pageEnd)));
                part = new StringBuilder();
                partNumber++;
            }
            if (!part.isEmpty()) {
                part.append('\n');
            }
            part.append(paragraph);
        }
        if (!part.isEmpty()) {
            target.add(new SectionDraft(
                    partNumber == 1 ? title : title + "（续" + partNumber + "）",
                    part.toString(), pageStart, Math.max(pageStart, pageEnd)));
        }
    }

    private boolean isHeading(String line) {
        return !line.isBlank() && line.length() <= 120 && HEADING_PATTERN.matcher(line).matches();
    }

    private String cleanHeading(String line) {
        return line.replaceFirst("^#{1,6}\\s*", "").trim();
    }

    private int count(String text, char target) {
        int result = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == target) {
                result++;
            }
        }
        return result;
    }

    public record SectionDraft(String title, String content, int pageStart, int pageEnd) {
    }
}
