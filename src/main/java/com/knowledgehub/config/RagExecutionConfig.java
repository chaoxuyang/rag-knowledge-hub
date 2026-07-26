package com.knowledgehub.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
public class RagExecutionConfig {

    @Bean(name = "ragRetrievalExecutor")
    public Executor ragRetrievalExecutor(RagProperties ragProperties) {
        int parallelism = Math.max(2, ragProperties.getRetrieval().getParallelism());
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(parallelism);
        executor.setMaxPoolSize(parallelism);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("rag-retrieval-");
        executor.initialize();
        return executor;
    }
}
