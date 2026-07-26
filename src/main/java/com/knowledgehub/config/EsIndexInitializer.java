package com.knowledgehub.config;

import co.elastic.clients.transport.endpoints.BooleanResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.elasticsearch.indices.ExistsRequest;
import co.elastic.clients.elasticsearch.indices.PutMappingRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.http.ConnectionClosedException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.io.StringReader;
import java.util.List;

import static com.knowledgehub.service.ElasticsearchService.FLAT_INDEX;
import static com.knowledgehub.service.ElasticsearchService.HIERARCHICAL_INDEX;

@Component
public class EsIndexInitializer implements CommandLineRunner {

    private static final Logger logger = LoggerFactory.getLogger(EsIndexInitializer.class);

    @Autowired
    private ElasticsearchClient esClient;

    @Autowired
    private ObjectMapper objectMapper;

    @Value("classpath:es-mappings/knowledge_base.json") // 加载 JSON 文件
    private org.springframework.core.io.Resource mappingResource;

    @Override
    public void run(String... args) throws Exception {
        try {
            initializeIndex();
        } catch (Exception exception) {
            // 特别处理连接关闭异常，尝试重新连接
            if (exception instanceof ConnectionClosedException || (exception.getCause() != null && exception.getCause() instanceof ConnectionClosedException)) {
                logger.error("Elasticsearch连接已关闭，等待5秒后重试...");
                try {
                    Thread.sleep(5000); // 等待5秒后重试
                    // 重新尝试初始化索引
                    initializeIndex();
                } catch (Exception retryException) {
                    logger.error("重试初始化索引失败，请检查Elasticsearch连接配置，比如说是否开启了 HTTPS 模式: {}", retryException.getMessage());
                    throw new RuntimeException("初始化索引失败，重试也未能成功", retryException);
                }
            } else {
                throw new RuntimeException("初始化索引失败", exception);
            }
        }
    }

    /**
     * 初始化索引的核心逻辑
     * @throws Exception
     */
    private void initializeIndex() throws Exception {
        for (String indexName : List.of(HIERARCHICAL_INDEX, FLAT_INDEX)) {
            initializeIndex(indexName);
        }
    }

    private void initializeIndex(String indexName) throws Exception {
        BooleanResponse existsResponse = esClient.indices().exists(
                ExistsRequest.of(e -> e.index(indexName)));
        if (!existsResponse.value()) {
            createIndex(indexName);
        } else {
            updateMapping(indexName);
            logger.info("索引 '{}' 已存在，已增量更新字段映射", indexName);
        }
    }

    /**
     * 创建索引
     * @throws Exception
     */
    private void createIndex(String indexName) throws Exception {
        // 读取 JSON 文件内容
        String mappingJson = readMappingJson();

        // 创建索引并应用映射
        CreateIndexRequest createIndexRequest = CreateIndexRequest.of(c -> c
                .index(indexName)
                .withJson(new StringReader(mappingJson)) // 使用 JSON 文件定义映射
        );
        esClient.indices().create(createIndexRequest);
        logger.info("索引 '{}' 已创建", indexName);
    }

    /**
     * 为已有索引补充新字段。ES 允许追加 mapping，无需删除历史数据。
     */
    private void updateMapping(String indexName) throws Exception {
        JsonNode root = objectMapper.readTree(readMappingJson());
        JsonNode mappings = root.path("mappings");
        PutMappingRequest request = PutMappingRequest.of(builder -> builder
                .index(indexName)
                .withJson(new StringReader(mappings.toString())));
        esClient.indices().putMapping(request);
    }

    private String readMappingJson() throws Exception {
        try (var input = mappingResource.getInputStream()) {
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
