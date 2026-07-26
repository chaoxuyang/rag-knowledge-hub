# RAG-KnowledgeHub

RAG-KnowledgeHub 是一个面向企业私域多源文档的自适应 Agentic RAG 系统。系统支持分片上传与异步入库，并通过文档结构树、语义路由、Hybrid/Tree/Deep 多路径检索以及证据驱动的迭代补证处理复杂问答。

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
- 分层索引：建立“文档-章节-分块”三级结构，保留标题、路径、页码和父子关系，并抽取文档类型、主题标签和关键实体。
- 向量检索：调用 Embedding API 生成 2048 维向量，并写入 Elasticsearch `dense_vector` 字段。
- 混合检索：BM25 与 Dense Vector 独立召回，使用 RRF 融合，并可对接 BGE/Jina Cross-Encoder 重排。
- 自适应路由：Query Planner 识别知识域、意图与复杂度，动态选择 Hybrid、Tree、Deep 检索路径。
- 迭代检索：Deep 路径执行问题拆解和并行检索，经证据充分性判断后生成 Gap Query 补证。
- 离线评测：覆盖事实、跨章节、多跳、无答案和权限隔离，输出 Recall@5、MRR@5、回答准确率与隔离通过率。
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
  -> 文档/章节/分块三级索引
  -> 主题标签、文档类型、关键实体抽取
  -> Embedding 向量化
  -> Elasticsearch 建立文本与向量索引
  -> 用户发起问题
  -> Query Planner 语义路由
  -> Hybrid / Tree / Deep
  -> BM25 + Dense 独立召回
  -> RRF 融合 + Cross-Encoder 重排
  -> 证据充分性判断
  -> 必要时生成 Gap Query 迭代补证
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

### 4. 分层结构与语义索引

文档解析基于 Apache Tika 的流式能力，建立文档、章节、分块三级结构节点。叶子分块保留章节标题、结构路径、页码和父节点 ID；入库阶段生成文档类型、主题标签及实体。同时写入平铺固定切片与分层语义切片两套索引，为不同复杂度的查询提供独立召回空间。

> 双索引会增加一次切片向量化与索引存储开销。升级前已入库的文档需要重新触发解析和向量化，以补齐 `knowledge_base_flat`；完成重建前，Hybrid 路径只覆盖已写入平铺索引的文档。

### 5. 自适应多路径检索

Query Planner 输出消歧查询、知识域、复杂度及检索路径。Hybrid 路径使用平铺索引执行 BM25 和 Dense Vector 召回，再按名次执行 RRF 融合；Tree 路径切换到分层索引，提高标题与章节摘要权重并展开同章节叶子；Deep 路径在分层索引中拆解子问题后并行检索。

### 6. 证据驱动的 Agentic RAG

Deep 路径对候选证据进行充分性判断。如果事实覆盖不足，则根据缺失信息生成 Gap Query 并再次并行检索，达到最大轮数或证据充分后，再以原问题执行 Cross-Encoder 重排并优先保留跨文档证据。简单查询不额外调用重排模型。整个过程保留原有用户、公开范围和组织标签权限过滤。

### 7. RAG 流式问答

聊天链路将证据编号、文件名、章节、页码、MD5 和内容拼接为可引用上下文。DeepSeek API 开启 `stream=true` 后，后端按 chunk 解析响应内容，并通过 WebSocket 实时推送给前端。

### 8. 离线评测

管理员可向 `POST /api/v1/admin/rag-evaluation` 提交标注集，系统实际执行检索和回答后，计算 Recall@5、MRR@5、回答准确率、无答案准确率、权限隔离通过率及延迟。数据格式与实验方法见 [评测说明](docs/evaluation/README.md)。

本地150题五级消融的实验设置、完整指标与失败结论见 [EnterpriseRAG-Bench 评测结果](docs/evaluation/results/enterprise-rag-150-local.md)。

> Cross-Encoder 默认关闭；配置 `RERANKER_ENABLED=true` 及对应的 Jina/TEI
> rerank 地址后才会执行模型重排。未配置或调用失败时，系统明确降级为 RRF 排名。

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
RERANKER_ENABLED=false
RERANKER_PROVIDER=jina
RERANKER_API_URL=
RERANKER_API_KEY=
RERANKER_MODEL=BAAI/bge-reranker-v2-m3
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
- 构建文档-章节-分块三级结构索引，并抽取主题标签、文档类型和关键实体。
- 通过 Query Planner 动态选择 Hybrid、Tree、Deep 检索路径。
- 实现 BM25 与 Dense Vector 独立召回、RRF 融合及 Cross-Encoder 重排。
- 实现问题拆解、并行检索、证据充分性判断和 Gap Query 迭代补证。
- 提供覆盖事实、跨章节、多跳、无答案及权限隔离的可复现评测链路。
- 基于 WebSocket 集成 DeepSeek Stream API，实现逐字生成的流式对话体验。
