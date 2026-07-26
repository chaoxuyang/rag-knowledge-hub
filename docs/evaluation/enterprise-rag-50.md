# EnterpriseRAG-Bench 50 题评测集

这套子集用于快速验证本项目的检索路由、分层检索、迭代检索和权限过滤。数据来源固定为 EnterpriseRAG-Bench `v1.0.0`；仓库只保存选题规则和准备脚本，不提交约 1.41 GB 的官方语料。

## 用例组成

| 本项目类别 | 数量 | 官方题型 |
|---|---:|---|
| `FACT` | 20 | basic 10 + semantic 10 |
| `CROSS_SECTION` | 10 | intra_document_reasoning 10 |
| `MULTI_HOP` | 10 | constrained 4 + project_related 4 + conflicting_info 2 |
| `NO_ANSWER` | 5 | info_not_found 5 |
| `ACCESS_ISOLATION` | 5 | 基于 5 个真实文档构造无权限用户检索 |

公开基准题共 45 道，权限隔离题是项目自定义扩展。两者必须分开汇报，不能把自定义权限题包装成官方排行榜题目。

## 1. 只生成选题和标准答案

在项目根目录执行：

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\evaluation\Prepare-EnterpriseRagBench.ps1
```

输出目录为 `benchmark-data/enterprise-rag-50`，包括：

- `selected-questions.jsonl`：45 道官方题目的原始记录；
- `benchmark-cases.json`：问题、金标准文档 ID、标准答案与原子事实；
- `manifest.json`：来源版本、题型分布和题库 SHA-256。

这一步不下载大语料，可以先检查选题是否符合预期。
本子集共需 53 个不同的金标准文档，固定 ID 清单见
`enterprise-rag-50.gold-documents.json`。
如果需要用于简历量化的正式规模，见
`enterprise-rag-150.md`；两套配置复用同一份官方 ZIP。

## 2. 生成可上传的小语料

推荐先从官方 `v1.0.0` Release 下载 `all_documents.zip`，再执行：

```powershell
powershell -ExecutionPolicy Bypass `
  -File .\scripts\evaluation\Prepare-EnterpriseRagBench.ps1 `
  -CorpusArchive D:\benchmark\all_documents.zip `
  -DistractorCount 500
```

也可以让脚本下载官方语料：

```powershell
powershell -ExecutionPolicy Bypass `
  -File .\scripts\evaluation\Prepare-EnterpriseRagBench.ps1 `
  -DownloadCorpus `
  -DistractorCount 500
```

脚本不会解压全部语料，只抽取所有金标准文档，并通过固定随机种子抽取 500 个干扰文档。输出还会增加：

- `corpus/`：需要上传的文本文件；
- `upload-manifest.json`：每个文件的 MD5、来源、上传用户、组织标签和公开状态；
- `rag-evaluation-cases.json`：可直接提交给当前评测接口的 50 条用例。

`DistractorCount=500` 适合本地快速回归，不等价于官方 50 万文档全量成绩。面试中应称为“EnterpriseRAG-Bench 的固定 50 题/轻量语料子集”。需要做更有说服力的实验时，可提高干扰文档数或直接跑官方全量语料。

当前接口使用脚本从标准答案中抽取的数字、标识符和实体做快速关键词判定，适合开发期回归，不等价于官方 LLM Judge。`benchmark-cases.json` 同时保留了 `goldAnswer` 和 `answerFacts`，后续接语义裁判或人工复核时应以这两个字段为准。

## 3. 准备三个测试用户

脚本默认使用：

- `benchmark-owner`：拥有 5 个私有金标准文档；
- `benchmark-user`：运行普通公开题；
- `benchmark-restricted`：无 `BENCHMARK_PRIVATE` 标签，用于权限隔离题。

用户名可通过 `-OwnerUserId`、`-EvaluationUserId` 和 `-RestrictedUserId` 修改。上传文件时严格按照 `upload-manifest.json` 的 `uploadAsUserId`、`orgTag` 和 `isPublic` 执行，否则权限隔离结果没有意义。

## 4. 执行评测

完成上传、异步解析和索引后，以管理员 JWT 调用：

```http
POST /api/v1/admin/rag-evaluation
Content-Type: application/json
Authorization: Bearer <admin-jwt>

< benchmark-data/enterprise-rag-50/rag-evaluation-cases.json
```

至少保留以下结果用于简历和面试复盘：

- `Recall@5`、`MRR@5`；
- 回答正确率、无答案识别率、权限隔离通过率；
- 平均耗时；
- 按 `FACT`、`CROSS_SECTION`、`MULTI_HOP` 分桶的结果；
- 固定切片/单路 Dense、Hybrid、Adaptive、Agentic、Rerank 的消融对比。

只写真实运行结果，并同时记录题库 SHA-256、语料文档数、干扰文档数、模型与配置，避免把模板数值当成实验结论。
