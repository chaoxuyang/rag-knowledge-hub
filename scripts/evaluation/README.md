# Local RAG ablation benchmark

`Run-RagAblation.mjs` runs a reproducible offline ablation over a prepared EnterpriseRAG-Bench subset.

It evaluates five variants:

1. fixed chunks + dense retrieval;
2. fixed chunks + BM25/dense/RRF;
3. hierarchical chunks + BM25/dense/RRF;
4. adaptive HYBRID/TREE/DEEP retrieval;
5. adaptive retrieval + DEEP-only Cross-Encoder reranking.

Install and run:

```powershell
cd scripts/evaluation
npm install
cd ../..
$env:HF_ENDPOINT = "https://hf-mirror.com"
node scripts/evaluation/Run-RagAblation.mjs `
  --dataset benchmark-data/enterprise-rag-150 `
  --output benchmark-results/enterprise-rag-150
```

Add `--generate-answers` to generate baseline and final answers with the local instruct model. Generated answers use the same 60% annotated-keyword judge as the Java evaluation service.

The script records models, hardware, seed, per-category metrics, per-case evidence, and a paired-bootstrap 95% confidence interval. Model and embedding caches stay under `scripts/evaluation/.cache/`; generated reports stay under `benchmark-results/`. Both directories are ignored by Git.

Security note: the current Transformers.js dependency tree reports no-fix advisories in the transitive `adm-zip` and `sharp` packages. This runner is therefore limited to trusted local benchmark/model assets and must not be exposed as an upload service. The benchmark preparation script uses .NET `ZipArchive`, not the affected Node ZIP package.
