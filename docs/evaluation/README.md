# RAG 离线评测

评测接口为 `POST /api/v1/admin/rag-evaluation`，需要管理员 JWT。请求体是标注用例数组，示例见 `rag-eval-template.json`。

用例分为五类：

- `FACT`：单文档事实问答。
- `CROSS_SECTION`：同一文档跨章节问题。
- `MULTI_HOP`：需要两份及以上文档的多跳推理。
- `NO_ANSWER`：知识库中没有答案的问题。
- `ACCESS_ISOLATION`：检索结果不得包含无权访问的文件。

字段说明：

- `relevantFileMd5s`：回答所需的文件，用于计算 Recall@5 和 MRR@5。
- `expectedAnswerKeywords`：答案中至少应覆盖 60% 的关键词。
- `forbiddenFileMd5s`：当前用户不可见的文件，用于权限隔离评测。
- `userId`：以该用户的真实权限执行检索，不能使用管理员代替。

建议先固定一版 80～150 条用例，再分别运行基线与当前版本：

1. 基线：关闭 Planner、Tree/Deep、RRF 和 reranker，仅保留单路向量 Top5。
2. Hybrid：BM25 + Dense + RRF。
3. Adaptive：Hybrid + Tree/Deep 路由。
4. Agentic：Adaptive + 证据判断 + Gap Query。
5. Rerank：Agentic + Cross-Encoder。

只有接口返回的真实指标才能写入简历；不要把模板中的占位值或开发预期写成实验结果。
