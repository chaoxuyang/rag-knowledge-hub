# EnterpriseRAG-Bench 150 题正式评测集

该配置用于简历量化和正式消融实验，与50题快速回归集并存。它复用同一份官方 `all_documents.zip`，共包含135道官方问题和15道自定义权限隔离问题。

## 分布

| 本项目类别 | 数量 | 官方题型 |
|---|---:|---|
| `FACT` | 60 | basic 30 + semantic 30 |
| `CROSS_SECTION` | 20 | intra_document_reasoning 20 |
| `MULTI_HOP` | 40 | project_related 16 + constrained 10 + conflicting_info 7 + completeness 7 |
| `NO_ANSWER` | 15 | info_not_found 15 |
| `ACCESS_ISOLATION` | 15 | 基于15个真实文档构造无权限用户检索 |

该配置采用固定种子和 SHA-256 在每种官方题型内分层抽样，避免连续编号或人工挑题造成偏差，共涉及230个不同的金标准文档。默认搭配5,000个固定随机种子的唯一干扰文档，比50题/500干扰文档更适合比较 Dense、Hybrid、Adaptive、Agentic 与 Rerank 版本。

## 生成

在项目根目录执行：

```powershell
powershell -ExecutionPolicy Bypass `
  -File .\scripts\evaluation\Prepare-EnterpriseRagBench.ps1 `
  -SelectionPath .\docs\evaluation\enterprise-rag-150.selection.json `
  -OutputDirectory .\benchmark-data\enterprise-rag-150 `
  -QuestionsPath .\benchmark-data\enterprise-rag-50\questions.jsonl `
  -CorpusArchive E:\agent\all_documents.zip `
  -DistractorCount 5000
```

输出包括：

- `benchmark-cases.json`：标准答案、原子事实和官方文档ID；
- `gold-document-ids.json`：230个不同的金标准文档ID；
- `corpus/`：230个金标准文档和5,000个干扰文档；
- `upload-manifest.json`：文件MD5、上传用户和权限配置；
- `rag-evaluation-cases.json`：可提交给当前评测接口的150条用例；
- `manifest.json`：题库、语料、随机种子和SHA-256信息。

50题集适合每次代码修改后的快速回归；150题集用于最终消融表和简历指标。回答正确率仍应使用 `goldAnswer`、`answerFacts` 配合语义裁判或人工抽检，关键词命中只能作为低成本开发指标。
