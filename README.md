# RAG-KnowledgeHub

RAG-KnowledgeHub 是一个面向知识检索与智能问答场景的企业知识库系统。系统围绕 RAG（Retrieval-Augmented Generation）链路设计，支持文档分片上传、断点续传、异步解析、向量化入库、混合检索、上下文增强 Prompt 构建以及 WebSocket 流式对话。

## 技术栈

后端：

- Spring Boot 3、Spring Security、Spring Data JPA
- MySQL、Redis、Elasticsearch 8、MinIO
- Kafka、WebSocket、WebFlux
- Apache Tika、HanLP
- DeepSeek Chat API、DashScope 兼容 Embedding API

前端：

- Vue 3、TypeScript、Vite
- Pinia、Vue Router、Naive UI、UnoCSS

## 核心功能

- 文档上传：支持 PDF、Word、TXT 等文档上传，前端按 5 MB 分片，后端基于 MD5 识别文件。
- 断点续传：基于 Redis BitMap 记录已上传分片，支持上传进度查询和中断恢复。
- 对象存储：分片文件存入 MinIO，合并阶段通过 MinIO Compose 完成服务端合并。
- 异步处理：文件合并后投递 Kafka 消息，由消费者异步执行解析、切片、向量化和索引写入。
- 文档解析：基于 Apache Tika 流式解析文档内容，结合语义切片策略生成文本片段。
- 向量检索：调用 Embedding API 生成 2048 维向量，并写入 Elasticsearch `dense_vector` 字段。
- 混合检索：结合 Elasticsearch IK 分词、KNN 向量召回和 BM25 Rescore 实现关键词 + 语义双路检索。
- RAG 问答：根据用户问题检索相关片段，构建上下文增强 Prompt，提升回答准确性。
- 流式对话：基于 WebSocket 长连接接收用户问题，并将大模型响应按 chunk 推送到前端。

## 系统流程

```text
用户上传文档
  -> 前端文件分片
  -> 后端接收分片
  -> Redis BitMap 记录上传状态
  -> MinIO 存储分片
  -> 合并完整文件
  -> Kafka 投递文件处理任务
  -> Tika 解析文档
  -> 语义切片
  -> Embedding 向量化
  -> Elasticsearch 建立文本与向量索引
  -> 用户发起问题
  -> KNN + BM25 混合检索
  -> 构建 RAG Prompt
  -> DeepSeek 流式生成
  -> WebSocket 推送到前端
```

## 关键实现

### 1. Kafka 异步文档处理

文件分片全部上传并合并后，系统将文件处理任务发送到 Kafka。消费者从文件存储中读取完整文档，依次执行解析、切片、Embedding 和 Elasticsearch 入库。该设计将上传链路和文档处理链路解耦，避免大文件解析阻塞用户请求。

### 2. Redis BitMap 断点续传

系统使用 Redis BitMap 维护文件分片上传状态。每个分片上传成功后，通过 `SETBIT` 标记对应下标；查询状态时批量读取 bitmap 并还原已上传分片列表。相比用 Set/List 记录分片状态，BitMap 更节省存储空间。

### 3. MinIO 分片存储与服务端合并

上传阶段每个分片独立存储到 MinIO。合并阶段按分片顺序读取对象路径，使用 MinIO Compose 将分片合成为完整文件，并清理临时分片对象。

### 4. 文档解析与语义切片

文档解析基于 Apache Tika 的流式解析能力，避免一次性加载大文件内容。解析后的文本先进入父块缓冲区，再按段落、句子和中文分词结果进行子切片，尽量保持上下文语义完整。

### 5. Elasticsearch 混合检索

知识库索引包含原文片段和 2048 维向量字段。检索时先将用户问题转换为向量，使用 KNN 召回候选片段，再结合文本 `match` 查询和 BM25 Rescore 对结果重排，实现语义相关性与关键词匹配的平衡。

### 6. RAG 流式问答

聊天链路先根据用户问题检索知识片段，再将片段编号、文件名、MD5 和内容拼接为上下文，注入到系统 Prompt 中。DeepSeek API 开启 `stream=true` 后，后端按 chunk 解析响应内容，并通过 WebSocket 实时推送给前端。

## 环境变量

敏感配置通过环境变量注入，示例见 [.env.example](./.env.example)。

常用变量：

```bash
MYSQL_USERNAME=root
MYSQL_PASSWORD=
REDIS_HOST=localhost
REDIS_PASSWORD=
MINIO_ACCESS_KEY=minioadmin
MINIO_SECRET_KEY=minioadmin
ELASTIC_USERNAME=elastic
ELASTIC_PASSWORD=
JWT_SECRET_KEY=change-me
ADMIN_PASSWORD=change-me
DEEPSEEK_API_KEY=
EMBEDDING_API_KEY=
```

## 本地启动

启动中间件：

```bash
docker compose -f docs/docker-compose.yaml up -d
```

启动后端：

```bash
mvn spring-boot:run
```

启动前端：

```bash
cd frontend
pnpm install
pnpm dev
```

默认后端地址为 `http://localhost:8081`，前端代理配置位于 `frontend/.env` 和 `frontend/build/config/proxy.ts`。

## 项目亮点

- 基于 Kafka 解耦上传、解析、切片、向量化和索引写入流程，提升文档处理链路的可扩展性。
- 基于 Redis BitMap 管理分片上传状态，结合 MinIO 实现大文件分片上传与断点续传。
- 基于 Elasticsearch IK 分词、KNN 向量召回和 BM25 重排实现混合检索。
- 构建完整 RAG 问答链路，将检索片段注入 Prompt，并结合上下文语义增强回答质量。
- 基于 WebSocket 集成 DeepSeek Stream API，实现逐字生成的流式对话体验。
