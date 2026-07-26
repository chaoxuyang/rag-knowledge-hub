package com.knowledgehub.service;

import com.knowledgehub.config.RagProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HierarchicalChunkingServiceTest {

    @Test
    void preservesHeadingAndPageBoundary() {
        RagProperties properties = new RagProperties();
        properties.getHierarchy().setSectionMaxChars(1000);
        HierarchicalChunkingService service =
                new HierarchicalChunkingService(properties);

        List<HierarchicalChunkingService.SectionDraft> sections =
                service.splitIntoSections("""
                        第一章 总则
                        这是第一章内容。
                        \f
                        第二章 付款
                        应在三十日内付款。
                        """, 1);

        assertEquals(2, sections.size());
        assertEquals("第一章 总则", sections.get(0).title());
        assertEquals("第二章 付款", sections.get(1).title());
        assertTrue(sections.get(1).pageStart() >= 2);
    }
}
