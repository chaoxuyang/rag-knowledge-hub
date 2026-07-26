package com.knowledgehub.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "rag")
public class RagProperties {

    private final Hierarchy hierarchy = new Hierarchy();
    private final Retrieval retrieval = new Retrieval();
    private final Reranker reranker = new Reranker();
    private final Metadata metadata = new Metadata();

    @Data
    public static class Hierarchy {
        private int sectionMaxChars = 6000;
        private int summaryMaxChars = 240;
    }

    @Data
    public static class Retrieval {
        private int candidateSize = 50;
        private int rrfRankConstant = 60;
        private int maxSubQueries = 4;
        private int maxAgentIterations = 2;
        private int parallelism = 4;
        private double evidenceThreshold = 0.62;
    }

    @Data
    public static class Reranker {
        private boolean enabled = false;
        private String url = "";
        private String apiKey = "";
        private String provider = "jina";
        private String model = "BAAI/bge-reranker-v2-m3";
        private int topN = 5;
    }

    @Data
    public static class Metadata {
        private boolean llmEnabled = true;
        private int maxSourceChars = 12000;
    }
}
