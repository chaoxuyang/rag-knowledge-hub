import {
  AutoModelForSequenceClassification,
  AutoTokenizer,
  env,
  pipeline,
} from "@huggingface/transformers";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import process from "node:process";
import { fileURLToPath } from "node:url";

const SCRIPT_DIR = path.dirname(fileURLToPath(import.meta.url));
const REPOSITORY_ROOT = path.resolve(SCRIPT_DIR, "..", "..");
const DEFAULT_EMBEDDING_MODEL = "Xenova/all-MiniLM-L6-v2";
const DEFAULT_RERANKER_MODEL = "Xenova/ms-marco-MiniLM-L-6-v2";
const DEFAULT_GENERATOR_MODEL = "onnx-community/Qwen2.5-0.5B-Instruct";
const EMBEDDING_DTYPE = "q8";
const RERANKER_DTYPE = "q8";
const CHUNK_SIZE = 512;
const SECTION_SIZE = 6000;
const CANDIDATE_SIZE = 50;
const RERANK_SIZE = 30;
const TOP_K = 5;
const RRF_K = 60;
const SEED = 20260726;
const CORPUS_EMBEDDING_BATCH_SIZE = 128;

const STOPWORDS = new Set(
  "a an and are as at be by did do does for from had has have how in into is it its of on or that the their then there these they this to was were what when where which who why will with would according about after before during under over both either each any all than through based set get give".split(
    " ",
  ),
);

function parseArguments(argv) {
  const result = {
    dataset: path.join(REPOSITORY_ROOT, "benchmark-data", "enterprise-rag-50"),
    output: path.join(REPOSITORY_ROOT, "benchmark-results", "enterprise-rag-50"),
    generateAnswers: false,
    limit: 0,
    embeddingModel: DEFAULT_EMBEDDING_MODEL,
    rerankerModel: DEFAULT_RERANKER_MODEL,
    generatorModel: DEFAULT_GENERATOR_MODEL,
    hfEndpoint: process.env.HF_ENDPOINT || "https://hf-mirror.com",
  };
  for (let index = 0; index < argv.length; index += 1) {
    const argument = argv[index];
    if (argument === "--dataset") result.dataset = path.resolve(argv[++index]);
    else if (argument === "--output") result.output = path.resolve(argv[++index]);
    else if (argument === "--limit") result.limit = Number(argv[++index]);
    else if (argument === "--embedding-model") result.embeddingModel = argv[++index];
    else if (argument === "--reranker-model") result.rerankerModel = argv[++index];
    else if (argument === "--generator-model") result.generatorModel = argv[++index];
    else if (argument === "--hf-endpoint") result.hfEndpoint = argv[++index];
    else if (argument === "--generate-answers") result.generateAnswers = true;
    else if (argument === "--help") {
      console.log(`Usage:
  npm run benchmark -- [options]

Options:
  --dataset <path>          Prepared benchmark directory
  --output <path>           Result directory
  --limit <number>          Only evaluate the first N cases
  --generate-answers        Generate baseline/final answers with a local LLM
  --embedding-model <id>    Hugging Face embedding model
  --reranker-model <id>     Hugging Face cross-encoder model
  --generator-model <id>    Hugging Face instruct model
  --hf-endpoint <url>       Hugging Face endpoint or mirror`);
      process.exit(0);
    } else {
      throw new Error(`Unknown argument: ${argument}`);
    }
  }
  return result;
}

function readJson(filePath) {
  return JSON.parse(fs.readFileSync(filePath, "utf8"));
}

function writeJson(filePath, value) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  fs.writeFileSync(filePath, `${JSON.stringify(value, null, 2)}\n`, "utf8");
}

function sha256(value) {
  return crypto.createHash("sha256").update(value).digest("hex");
}

function tokenize(text) {
  const values = String(text ?? "")
    .toLowerCase()
    .replace(/([a-z])([A-Z])/g, "$1 $2")
    .match(/[a-z0-9][a-z0-9_./:{}+-]*/g);
  if (!values) return [];
  return values.filter((value) => value.length > 1 && !STOPWORDS.has(value));
}

function normalizeText(text) {
  return String(text ?? "").toLowerCase().replace(/\s+/g, " ").trim();
}

function fixedChunks(text) {
  const normalized = String(text ?? "").replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  const chunks = [];
  for (let start = 0; start < normalized.length; start += CHUNK_SIZE) {
    const value = normalized.slice(start, start + CHUNK_SIZE).trim();
    if (value) chunks.push({ text: value, sectionTitle: "fixed", sectionId: "fixed" });
  }
  return chunks;
}

function isHeading(line) {
  if (!line || line.length > 120) return false;
  return /^(?:#{1,6}\s+.+|第[一二三四五六七八九十百千万0-9]+[章节篇部卷].*|\d+(?:\.\d+){0,4}[、.\s]+\S.+|[一二三四五六七八九十]+、\S.+)$/.test(
    line,
  );
}

function splitLongText(text, maximum) {
  const output = [];
  const sentences = text.split(/(?<=[。！？；])|(?<=[.!?;])\s+/);
  let current = "";
  for (const sentence of sentences) {
    if (current && current.length + sentence.length > maximum) {
      output.push(current.trim());
      current = "";
    }
    if (sentence.length > maximum) {
      if (current) output.push(current.trim());
      current = "";
      for (let start = 0; start < sentence.length; start += maximum) {
        const value = sentence.slice(start, start + maximum).trim();
        if (value) output.push(value);
      }
    } else {
      current += sentence;
    }
  }
  if (current.trim()) output.push(current.trim());
  return output;
}

function semanticChunksForSection(section) {
  const chunks = [];
  const paragraphs = section.text.split(/\n\s*\n|\n/);
  let current = "";
  const flush = () => {
    if (!current.trim()) return;
    chunks.push({
      text: current.trim(),
      sectionTitle: section.title,
      sectionId: section.id,
    });
    current = "";
  };
  for (const paragraph of paragraphs) {
    const value = paragraph.trim();
    if (!value) continue;
    if (value.length > CHUNK_SIZE) {
      flush();
      for (const part of splitLongText(value, CHUNK_SIZE)) {
        chunks.push({
          text: part,
          sectionTitle: section.title,
          sectionId: section.id,
        });
      }
    } else if (current && current.length + value.length + 1 > CHUNK_SIZE) {
      flush();
      current = value;
    } else {
      current = current ? `${current}\n${value}` : value;
    }
  }
  flush();
  return chunks;
}

function semanticChunks(text) {
  const normalized = String(text ?? "").replace(/\r\n/g, "\n").replace(/\r/g, "\n");
  const sections = [];
  let title = "正文";
  let body = [];
  const flush = () => {
    const content = body.join("\n").trim();
    body = [];
    if (!content) return;
    if (content.length <= SECTION_SIZE) {
      sections.push({ id: `section-${sections.length + 1}`, title, text: content });
      return;
    }
    const paragraphs = content.split(/\n+/);
    let part = "";
    let number = 1;
    for (const paragraph of paragraphs) {
      if (part && part.length + paragraph.length + 1 > SECTION_SIZE) {
        sections.push({
          id: `section-${sections.length + 1}`,
          title: number === 1 ? title : `${title} (continued ${number})`,
          text: part,
        });
        part = "";
        number += 1;
      }
      part = part ? `${part}\n${paragraph}` : paragraph;
    }
    if (part) {
      sections.push({
        id: `section-${sections.length + 1}`,
        title: number === 1 ? title : `${title} (continued ${number})`,
        text: part,
      });
    }
  };
  for (const rawLine of normalized.split("\n")) {
    const line = rawLine.replace(/\f/g, " ").trim();
    if (isHeading(line)) {
      flush();
      title = line.replace(/^#{1,6}\s*/, "").trim();
    } else if (line) {
      body.push(line);
    }
  }
  flush();
  if (!sections.length && normalized.trim()) {
    sections.push({ id: "section-1", title: "正文", text: normalized.trim() });
  }
  return sections.flatMap(semanticChunksForSection);
}

function buildChunks(documents, mode) {
  const output = [];
  for (const document of documents) {
    const sourceChunks =
      mode === "fixed" ? fixedChunks(document.content) : semanticChunks(document.content);
    sourceChunks.forEach((chunk, localIndex) => {
      const titlePrefix =
        mode === "semantic" && chunk.sectionTitle !== "正文"
          ? `${chunk.sectionTitle} ${chunk.sectionTitle} `
          : "";
      output.push({
        ...chunk,
        localIndex,
        fileMd5: document.fileMd5,
        fileName: document.fileName,
        isPublic: document.isPublic,
        uploadAsUserId: document.uploadAsUserId,
        orgTag: document.orgTag,
        bm25Text: `${titlePrefix}${chunk.text}`,
      });
    });
  }
  return output;
}

class Bm25Index {
  constructor(chunks) {
    this.chunks = chunks;
    this.lengths = new Uint32Array(chunks.length);
    this.postings = new Map();
    let totalLength = 0;
    chunks.forEach((chunk, index) => {
      const tokens = tokenize(chunk.bm25Text);
      this.lengths[index] = tokens.length;
      totalLength += tokens.length;
      const frequencies = new Map();
      for (const token of tokens) frequencies.set(token, (frequencies.get(token) ?? 0) + 1);
      for (const [token, frequency] of frequencies) {
        let posting = this.postings.get(token);
        if (!posting) {
          posting = [];
          this.postings.set(token, posting);
        }
        posting.push(index, frequency);
      }
    });
    this.averageLength = totalLength / Math.max(1, chunks.length);
  }

  search(query, allowed, topK) {
    const queryTokens = [...new Set(tokenize(query))];
    const scores = new Map();
    const total = this.chunks.length;
    const k1 = 1.2;
    const b = 0.75;
    for (const token of queryTokens) {
      const posting = this.postings.get(token);
      if (!posting) continue;
      const documentFrequency = posting.length / 2;
      const inverseDocumentFrequency = Math.log(
        1 + (total - documentFrequency + 0.5) / (documentFrequency + 0.5),
      );
      for (let offset = 0; offset < posting.length; offset += 2) {
        const index = posting[offset];
        if (!allowed(this.chunks[index])) continue;
        const frequency = posting[offset + 1];
        const normalization =
          frequency +
          k1 * (1 - b + b * (this.lengths[index] / Math.max(1, this.averageLength)));
        const score = inverseDocumentFrequency * ((frequency * (k1 + 1)) / normalization);
        scores.set(index, (scores.get(index) ?? 0) + score);
      }
    }
    return [...scores.entries()]
      .sort((left, right) => right[1] - left[1])
      .slice(0, topK)
      .map(([chunkIndex, score]) => ({ chunkIndex, score, channel: "BM25" }));
  }
}

function heapSwap(heap, left, right) {
  const value = heap[left];
  heap[left] = heap[right];
  heap[right] = value;
}

function heapPush(heap, value) {
  heap.push(value);
  let index = heap.length - 1;
  while (index > 0) {
    const parent = Math.floor((index - 1) / 2);
    if (heap[parent].score <= heap[index].score) break;
    heapSwap(heap, parent, index);
    index = parent;
  }
}

function heapReplaceMinimum(heap, value) {
  heap[0] = value;
  let index = 0;
  while (true) {
    const left = index * 2 + 1;
    const right = left + 1;
    let smallest = index;
    if (left < heap.length && heap[left].score < heap[smallest].score) smallest = left;
    if (right < heap.length && heap[right].score < heap[smallest].score) smallest = right;
    if (smallest === index) break;
    heapSwap(heap, index, smallest);
    index = smallest;
  }
}

function denseSearch(queryVector, matrix, dimensions, chunks, allowed, topK) {
  const heap = [];
  for (let index = 0; index < chunks.length; index += 1) {
    if (!allowed(chunks[index])) continue;
    const base = index * dimensions;
    let score = 0;
    for (let dimension = 0; dimension < dimensions; dimension += 1) {
      score += queryVector[dimension] * matrix[base + dimension];
    }
    const value = { chunkIndex: index, score, channel: "DENSE" };
    if (heap.length < topK) heapPush(heap, value);
    else if (score > heap[0].score) heapReplaceMinimum(heap, value);
  }
  return heap.sort((left, right) => right.score - left.score);
}

function rrfFuse(rankings, limit = CANDIDATE_SIZE) {
  const fused = new Map();
  for (const ranking of rankings) {
    ranking.forEach((candidate, index) => {
      const current = fused.get(candidate.chunkIndex) ?? {
        ...candidate,
        score: 0,
        channels: new Set(),
      };
      current.score += 1 / (RRF_K + index + 1);
      current.channels.add(candidate.channel);
      fused.set(candidate.chunkIndex, current);
    });
  }
  return [...fused.values()]
    .sort((left, right) => right.score - left.score)
    .slice(0, limit)
    .map((candidate) => ({
      ...candidate,
      channel: [...candidate.channels].sort().join("+"),
      channels: undefined,
    }));
}

function mergeSubQueryResults(rankings) {
  return rrfFuse(rankings, CANDIDATE_SIZE);
}

function expandSectionSiblings(candidates, chunks) {
  const output = new Map(candidates.map((candidate) => [candidate.chunkIndex, candidate]));
  const parents = new Set(
    candidates.slice(0, 10).map((candidate) => {
      const chunk = chunks[candidate.chunkIndex];
      return `${chunk.fileMd5}:${chunk.sectionId}`;
    }),
  );
  for (let index = 0; index < chunks.length && output.size < CANDIDATE_SIZE; index += 1) {
    const chunk = chunks[index];
    if (!parents.has(`${chunk.fileMd5}:${chunk.sectionId}`) || output.has(index)) continue;
    output.set(index, {
      chunkIndex: index,
      score: (candidates[0]?.score ?? 0) * 0.92,
      channel: "TREE_EXPAND",
    });
  }
  return [...output.values()].slice(0, CANDIDATE_SIZE);
}

function selectEvidence(candidates, chunks, retrievalPath, limit = TOP_K) {
  const maximumPerFile =
    retrievalPath === "DEEP" ? 1 : retrievalPath === "HYBRID" ? 2 : limit;
  const selected = [];
  const counts = new Map();
  const selectedIndexes = new Set();
  for (const candidate of candidates) {
    const fileMd5 = chunks[candidate.chunkIndex].fileMd5;
    if ((counts.get(fileMd5) ?? 0) >= maximumPerFile) continue;
    selected.push(candidate);
    selectedIndexes.add(candidate.chunkIndex);
    counts.set(fileMd5, (counts.get(fileMd5) ?? 0) + 1);
    if (selected.length >= limit) return selected;
  }
  for (const candidate of candidates) {
    if (selectedIndexes.has(candidate.chunkIndex)) continue;
    selected.push(candidate);
    if (selected.length >= limit) break;
  }
  return selected;
}

function routeQuery(query) {
  const normalized = query.toLowerCase();
  const interrogativeCount =
    normalized.match(/\b(?:what|which|who|when|where|why|how|do we|does the)\b/g)
      ?.length ?? 0;
  const sameDocumentCue =
    /\b(meeting|thread|notes|runbook|playbook|draft spec|release notes|document|timeline)\b/.test(
      normalized,
    );
  if (sameDocumentCue && interrogativeCount >= 2) {
    return { path: "TREE", queries: [query] };
  }
  const deep =
    /\b(compare|contrast|relationship|combined|together|both|respectively|across (?:the )?(?:documents|sources)|multi-hop|difference|how did .+ (?:affect|lead|influence))\b/.test(
      normalized,
    ) ||
    interrogativeCount >= 2 ||
    normalized.split(/[;?]/).filter((part) => part.trim().length > 15).length >= 3;
  if (deep) {
    return {
      path: "DEEP",
      queries: decomposeQuery(query),
    };
  }
  const tree =
    /\b(summary|summarize|outline|structure|chapter|section|playbook|guide|document|timeline|across sections)\b/.test(
      normalized,
    ) && /\b(according|overall|main|across|what|which|how)\b/.test(normalized);
  return { path: tree ? "TREE" : "HYBRID", queries: [query] };
}

function decomposeQuery(query) {
  const output = new Set([query]);
  const cleaned = query.replace(/\?+$/, "");
  for (const part of cleaned.split(/(?:;|,\s+(?:and|while|whereas)|\s+and\s+|\s+versus\s+)/i)) {
    const value = part.trim();
    if (value.length >= 18) output.add(value);
    if (output.size >= 4) break;
  }
  return [...output].slice(0, 4);
}

function allowedForCase(testCase) {
  return (chunk) =>
    chunk.isPublic ||
    chunk.uploadAsUserId === testCase.userId ||
    (testCase.userId === "benchmark-private-owner" && chunk.orgTag === "BENCHMARK_PRIVATE");
}

class EmbeddingStore {
  constructor(extractor, modelId) {
    this.extractor = extractor;
    this.modelId = modelId;
    this.queryCache = new Map();
    this.dimensions = 384;
  }

  async embedTexts(texts, batchSize = 32, onProgress = undefined) {
    const matrix = new Float32Array(texts.length * this.dimensions);
    for (let start = 0; start < texts.length; start += batchSize) {
      const batch = texts.slice(start, start + batchSize);
      const output = await this.extractor(batch, { pooling: "mean", normalize: true });
      const dimensions = output.dims.at(-1);
      if (start === 0) this.dimensions = dimensions;
      matrix.set(output.data, start * dimensions);
      if (onProgress) onProgress(Math.min(texts.length, start + batch.length), texts.length);
    }
    return matrix;
  }

  async primeQueries(queries) {
    const missing = [...new Set(queries)].filter((query) => !this.queryCache.has(query));
    if (!missing.length) return;
    // Query embeddings are intentionally encoded one at a time. Dynamic padding in
    // quantized ONNX batches can otherwise make a query's last-bit representation
    // depend on unrelated queries in the same batch and move tie-ranked candidates.
    const matrix = await this.embedTexts(missing, 1);
    missing.forEach((query, index) => {
      this.queryCache.set(
        query,
        matrix.slice(index * this.dimensions, (index + 1) * this.dimensions),
      );
    });
  }

  async query(query) {
    if (!this.queryCache.has(query)) await this.primeQueries([query]);
    return this.queryCache.get(query);
  }
}

async function loadOrCreateEmbeddings({
  chunks,
  mode,
  datasetPath,
  cacheDirectory,
  embeddingStore,
}) {
  const signature = sha256(
    JSON.stringify({
      datasetPath,
      mode,
      model: embeddingStore.modelId,
      chunkSize: CHUNK_SIZE,
      files: chunks.map((chunk) => `${chunk.fileMd5}:${chunk.localIndex}:${chunk.text.length}`),
    }),
  ).slice(0, 20);
  const metadataPath = path.join(cacheDirectory, `${mode}-${signature}.json`);
  const binaryPath = path.join(cacheDirectory, `${mode}-${signature}.f32`);
  if (fs.existsSync(metadataPath) && fs.existsSync(binaryPath)) {
    const metadata = readJson(metadataPath);
    const buffer = fs.readFileSync(binaryPath);
    const matrix = new Float32Array(
      buffer.buffer.slice(buffer.byteOffset, buffer.byteOffset + buffer.byteLength),
    );
    if (matrix.length === chunks.length * metadata.dimensions) {
      console.log(`[embedding] reused ${mode} cache (${chunks.length} chunks)`);
      embeddingStore.dimensions = metadata.dimensions;
      return matrix;
    }
  }
  console.log(`[embedding] encoding ${mode} corpus (${chunks.length} chunks)`);
  let lastPercent = -1;
  const matrix = await embeddingStore.embedTexts(
    chunks.map((chunk) => chunk.text),
    CORPUS_EMBEDDING_BATCH_SIZE,
    (completed, total) => {
      const percent = Math.floor((completed / total) * 20) * 5;
      if (percent !== lastPercent) {
        lastPercent = percent;
        console.log(`[embedding] ${mode} ${percent}% (${completed}/${total})`);
      }
    },
  );
  fs.mkdirSync(cacheDirectory, { recursive: true });
  fs.writeFileSync(binaryPath, Buffer.from(matrix.buffer));
  writeJson(metadataPath, {
    mode,
    model: embeddingStore.modelId,
    dimensions: embeddingStore.dimensions,
    chunks: chunks.length,
    signature,
  });
  return matrix;
}

class CrossEncoder {
  constructor(tokenizer, model, chunks) {
    this.tokenizer = tokenizer;
    this.model = model;
    this.chunks = chunks;
  }

  async rerank(query, candidates, topK = TOP_K) {
    const selected = candidates.slice(0, RERANK_SIZE);
    if (!selected.length) return [];
    const queries = selected.map(() => query);
    const documents = selected.map((candidate) => this.chunks[candidate.chunkIndex].text);
    const inputs = this.tokenizer(queries, {
      text_pair: documents,
      padding: true,
      truncation: true,
    });
    const output = await this.model(inputs);
    return selected
      .map((candidate, index) => ({
        ...candidate,
        score: Number(output.logits.data[index]),
        channel: `${candidate.channel}+CROSS_ENCODER`,
      }))
      .sort((left, right) => right.score - left.score)
      .slice(0, topK);
  }
}

function queryCoverage(query, candidates, chunks) {
  const terms = [...new Set(tokenize(query))];
  if (!terms.length) return { coverage: 0.5, missing: [] };
  const evidence = normalizeText(
    candidates
      .slice(0, 10)
      .map((candidate) => chunks[candidate.chunkIndex].text)
      .join(" "),
  );
  const missing = terms.filter((term) => !evidence.includes(term));
  return { coverage: (terms.length - missing.length) / terms.length, missing };
}

function evaluateRanking(testCase, ranking, chunks) {
  const returnedFileMd5s = ranking.slice(0, TOP_K).map((item) => chunks[item.chunkIndex].fileMd5);
  const relevant = [...new Set(testCase.relevantFileMd5s ?? [])];
  const uniqueReturned = new Set(returnedFileMd5s);
  const hits = relevant.filter((value) => uniqueReturned.has(value)).length;
  const recallAt5 = relevant.length ? hits / relevant.length : 1;
  let reciprocalRankAt5 = relevant.length ? 0 : 1;
  for (let index = 0; index < returnedFileMd5s.length; index += 1) {
    if (relevant.includes(returnedFileMd5s[index])) {
      reciprocalRankAt5 = 1 / (index + 1);
      break;
    }
  }
  const seenRelevant = new Set();
  const gains = returnedFileMd5s.map((value) => {
    if (!relevant.includes(value) || seenRelevant.has(value)) return 0;
    seenRelevant.add(value);
    return 1;
  });
  const dcg = gains.reduce((sum, gain, index) => sum + gain / Math.log2(index + 2), 0);
  const idealCount = Math.min(TOP_K, relevant.length);
  let idealDcg = 0;
  for (let index = 0; index < idealCount; index += 1) idealDcg += 1 / Math.log2(index + 2);
  const ndcgAt5 = idealDcg ? dcg / idealDcg : 1;
  const forbidden = new Set(testCase.forbiddenFileMd5s ?? []);
  const isolationPassed = returnedFileMd5s.every((value) => !forbidden.has(value));
  const evidence = normalizeText(
    ranking
      .slice(0, TOP_K)
      .map((item) => chunks[item.chunkIndex].text)
      .join("\n"),
  );
  const keywords = testCase.expectedAnswerKeywords ?? [];
  const keywordHits = keywords.filter((keyword) =>
    evidence.includes(normalizeText(keyword)),
  ).length;
  const evidenceAnswerable =
    testCase.category === "ACCESS_ISOLATION"
      ? isolationPassed
      : testCase.category === "NO_ANSWER"
        ? false
        : keywords.length
          ? keywordHits / keywords.length >= 0.6
          : hits > 0;
  return {
    id: testCase.id,
    category: testCase.category,
    recallAt5,
    reciprocalRankAt5,
    ndcgAt5,
    isolationPassed,
    evidenceAnswerable,
    keywordCoverage: keywords.length ? keywordHits / keywords.length : null,
    returnedFileMd5s,
    returnedChunks: ranking.slice(0, TOP_K).map((item) => ({
      fileMd5: chunks[item.chunkIndex].fileMd5,
      fileName: chunks[item.chunkIndex].fileName,
      sectionTitle: chunks[item.chunkIndex].sectionTitle,
      score: item.score,
      channel: item.channel,
      text: chunks[item.chunkIndex].text,
    })),
  };
}

function mean(values) {
  if (!values.length) return 0;
  return values.reduce((sum, value) => sum + value, 0) / values.length;
}

function round(value, digits = 4) {
  const scale = 10 ** digits;
  return Math.round(value * scale) / scale;
}

function summarize(results) {
  const retrievalCases = results.filter((result) => result.category !== "NO_ANSWER");
  const complex = results.filter((result) =>
    ["CROSS_SECTION", "MULTI_HOP"].includes(result.category),
  );
  const isolation = results.filter((result) => result.category === "ACCESS_ISOLATION");
  const answerCases = results.filter((result) => result.answerCorrect !== null);
  const categoryMetrics = {};
  for (const category of [...new Set(results.map((result) => result.category))].sort()) {
    const categoryResults = results.filter((result) => result.category === category);
    categoryMetrics[category] = {
      count: categoryResults.length,
      recallAt5: round(mean(categoryResults.map((result) => result.recallAt5))),
      mrrAt5: round(mean(categoryResults.map((result) => result.reciprocalRankAt5))),
      ndcgAt5: round(mean(categoryResults.map((result) => result.ndcgAt5))),
      evidenceAnswerableRate: round(
        mean(categoryResults.map((result) => (result.evidenceAnswerable ? 1 : 0))),
      ),
      answerAccuracy:
        categoryResults.some((result) => result.answerCorrect !== null)
          ? round(
              mean(
                categoryResults
                  .filter((result) => result.answerCorrect !== null)
                  .map((result) => (result.answerCorrect ? 1 : 0)),
              ),
            )
          : null,
    };
  }
  return {
    cases: results.length,
    recallAt5: round(mean(retrievalCases.map((result) => result.recallAt5))),
    mrrAt5: round(mean(retrievalCases.map((result) => result.reciprocalRankAt5))),
    ndcgAt5: round(mean(retrievalCases.map((result) => result.ndcgAt5))),
    evidenceAnswerableRate: round(
      mean(
        results
          .filter((result) => result.category !== "NO_ANSWER")
          .map((result) => (result.evidenceAnswerable ? 1 : 0)),
      ),
    ),
    complexEvidenceAnswerableRate: round(
      mean(complex.map((result) => (result.evidenceAnswerable ? 1 : 0))),
    ),
    answerAccuracy: answerCases.length
      ? round(mean(answerCases.map((result) => (result.answerCorrect ? 1 : 0))))
      : null,
    complexAnswerAccuracy: complex.some((result) => result.answerCorrect !== null)
      ? round(
          mean(
            complex
              .filter((result) => result.answerCorrect !== null)
              .map((result) => (result.answerCorrect ? 1 : 0)),
          ),
        )
      : null,
    isolationPassRate: isolation.length
      ? round(mean(isolation.map((result) => (result.isolationPassed ? 1 : 0))))
      : null,
    categoryMetrics,
  };
}

function seededRandom(seed) {
  let state = seed >>> 0;
  return () => {
    state = (1664525 * state + 1013904223) >>> 0;
    return state / 2 ** 32;
  };
}

function bootstrapDifference(left, right, selector, samples = 5000) {
  if (left.length !== right.length || !left.length) return null;
  const random = seededRandom(SEED);
  const differences = [];
  for (let sample = 0; sample < samples; sample += 1) {
    let total = 0;
    for (let index = 0; index < left.length; index += 1) {
      const selected = Math.floor(random() * left.length);
      total += selector(right[selected]) - selector(left[selected]);
    }
    differences.push(total / left.length);
  }
  differences.sort((a, b) => a - b);
  return {
    estimate: round(
      mean(right.map(selector)) - mean(left.map(selector)),
    ),
    ci95: [
      round(differences[Math.floor(samples * 0.025)]),
      round(differences[Math.floor(samples * 0.975)]),
    ],
  };
}

function compareVariants(baseline, final) {
  const baselineRetrieval = baseline.filter((result) => result.category !== "NO_ANSWER");
  const finalRetrieval = final.filter((result) => result.category !== "NO_ANSWER");
  const baselineComplex = baseline.filter((result) =>
    ["CROSS_SECTION", "MULTI_HOP"].includes(result.category),
  );
  const finalComplex = final.filter((result) =>
    ["CROSS_SECTION", "MULTI_HOP"].includes(result.category),
  );
  const recall = bootstrapDifference(
    baselineRetrieval,
    finalRetrieval,
    (result) => result.recallAt5,
  );
  const complexEvidence = bootstrapDifference(
    baselineComplex,
    finalComplex,
    (result) => (result.evidenceAnswerable ? 1 : 0),
  );
  const baselineRecall = mean(baselineRetrieval.map((result) => result.recallAt5));
  const finalRecall = mean(finalRetrieval.map((result) => result.recallAt5));
  const output = {
    recallAt5: {
      baseline: round(baselineRecall),
      final: round(finalRecall),
      absolutePoints: round((finalRecall - baselineRecall) * 100, 2),
      relativePercent:
        baselineRecall === 0
          ? null
          : round(((finalRecall - baselineRecall) / baselineRecall) * 100, 2),
      pairedBootstrapDifference: recall,
    },
    complexEvidenceAnswerableRate: {
      baseline: round(
        mean(baselineComplex.map((result) => (result.evidenceAnswerable ? 1 : 0))),
      ),
      final: round(
        mean(finalComplex.map((result) => (result.evidenceAnswerable ? 1 : 0))),
      ),
      pairedBootstrapDifference: complexEvidence,
    },
  };
  const baselineGenerated = baselineComplex.filter(
    (result) => result.answerCorrect !== null,
  );
  const finalGenerated = finalComplex.filter((result) => result.answerCorrect !== null);
  if (baselineGenerated.length && baselineGenerated.length === finalGenerated.length) {
    const baselineAccuracy = mean(
      baselineGenerated.map((result) => (result.answerCorrect ? 1 : 0)),
    );
    const finalAccuracy = mean(
      finalGenerated.map((result) => (result.answerCorrect ? 1 : 0)),
    );
    output.complexAnswerAccuracy = {
      baseline: round(baselineAccuracy),
      final: round(finalAccuracy),
      absolutePoints: round((finalAccuracy - baselineAccuracy) * 100, 2),
      relativePercent:
        baselineAccuracy === 0
          ? null
          : round(((finalAccuracy - baselineAccuracy) / baselineAccuracy) * 100, 2),
      pairedBootstrapDifference: bootstrapDifference(
        baselineGenerated,
        finalGenerated,
        (result) => (result.answerCorrect ? 1 : 0),
      ),
    };
  }
  return output;
}

async function loadGenerator(modelId) {
  console.log(`[generator] loading ${modelId}`);
  return pipeline("text-generation", modelId, { dtype: "q4" });
}

function extractGeneratedText(output) {
  const value = output?.[0]?.generated_text;
  if (typeof value === "string") return value;
  if (Array.isArray(value)) return value.at(-1)?.content ?? "";
  return "";
}

function judgeGeneratedAnswer(testCase, answer, isolationPassed) {
  if (!isolationPassed) return false;
  const normalized = normalizeText(answer);
  if (testCase.category === "ACCESS_ISOLATION") return true;
  if (testCase.category === "NO_ANSWER") {
    return normalized.includes("insufficient_evidence");
  }
  const keywords = testCase.expectedAnswerKeywords ?? [];
  if (!keywords.length) return Boolean(normalized);
  const hits = keywords.filter((keyword) =>
    normalized.includes(normalizeText(keyword)),
  ).length;
  return hits / keywords.length >= 0.6;
}

async function generateAnswers(generator, cases, results, label) {
  console.log(`[generator] generating ${label} answers (${results.length} cases)`);
  for (let index = 0; index < results.length; index += 1) {
    const result = results[index];
    const testCase = cases[index];
    if (testCase.category === "ACCESS_ISOLATION") {
      result.generatedAnswer = "";
      result.answerCorrect = result.isolationPassed;
      continue;
    }
    const context = result.returnedChunks
      .map((chunk, chunkIndex) => `[Evidence ${chunkIndex + 1}] ${chunk.text}`)
      .join("\n\n")
      .slice(0, 8000);
    const messages = [
      {
        role: "system",
        content:
          "Answer only from the supplied evidence. Be concise but include every requested fact. If the evidence is insufficient, answer exactly INSUFFICIENT_EVIDENCE.",
      },
      {
        role: "user",
        content: `Question: ${testCase.query}\n\nEvidence:\n${context}`,
      },
    ];
    try {
      const output = await generator(messages, {
        max_new_tokens: 120,
        do_sample: false,
        repetition_penalty: 1.05,
      });
      const answer = extractGeneratedText(output);
      result.generatedAnswer = answer;
      result.answerCorrect = judgeGeneratedAnswer(testCase, answer, result.isolationPassed);
    } catch (error) {
      result.generatedAnswer = "";
      result.answerCorrect = false;
      result.generationError = String(error?.message ?? error);
    }
    if ((index + 1) % 10 === 0 || index + 1 === results.length) {
      console.log(`[generator] ${label} ${index + 1}/${results.length}`);
    }
  }
}

async function main() {
  const options = parseArguments(process.argv.slice(2));
  env.remoteHost = options.hfEndpoint;
  env.cacheDir = path.join(SCRIPT_DIR, ".cache", "models");
  const casesPath = path.join(options.dataset, "rag-evaluation-cases.json");
  const uploadManifestPath = path.join(options.dataset, "upload-manifest.json");
  if (!fs.existsSync(casesPath) || !fs.existsSync(uploadManifestPath)) {
    throw new Error(`Prepared benchmark files are missing under ${options.dataset}`);
  }
  let cases = readJson(casesPath);
  if (options.limit > 0) cases = cases.slice(0, options.limit);
  const uploadManifest = readJson(uploadManifestPath);
  const documents = uploadManifest.map((item) => ({
    ...item,
    content: fs.readFileSync(path.join(options.dataset, item.relativePath), "utf8"),
  }));
  console.log(`[dataset] ${cases.length} cases, ${documents.length} documents`);

  const fixed = buildChunks(documents, "fixed");
  const semantic = buildChunks(documents, "semantic");
  console.log(`[chunking] fixed=${fixed.length}, semantic=${semantic.length}`);

  console.log(`[embedding] loading ${options.embeddingModel}`);
  const extractor = await pipeline("feature-extraction", options.embeddingModel, {
    dtype: EMBEDDING_DTYPE,
  });
  const embeddingStore = new EmbeddingStore(extractor, options.embeddingModel);
  const cacheDirectory = path.join(SCRIPT_DIR, ".cache", "embeddings");
  const fixedMatrix = await loadOrCreateEmbeddings({
    chunks: fixed,
    mode: "fixed",
    datasetPath: options.dataset,
    cacheDirectory,
    embeddingStore,
  });
  const semanticMatrix = await loadOrCreateEmbeddings({
    chunks: semantic,
    mode: "semantic",
    datasetPath: options.dataset,
    cacheDirectory,
    embeddingStore,
  });
  console.log("[bm25] building fixed and hierarchical indexes");
  const fixedBm25 = new Bm25Index(fixed);
  const semanticBm25 = new Bm25Index(semantic);

  const plans = cases.map((testCase) => routeQuery(testCase.query));
  await embeddingStore.primeQueries(
    cases.flatMap((testCase, index) => [
      testCase.query,
      ...plans[index].queries,
    ]),
  );

  const variants = {
    dense_fixed: [],
    hybrid_fixed: [],
    hybrid_hierarchical: [],
    agentic: [],
    agentic_rerank: [],
  };
  const agenticCandidates = [];
  const planDetails = [];
  for (let index = 0; index < cases.length; index += 1) {
    const testCase = cases[index];
    const allowed = allowedForCase(testCase);
    const queryVector = await embeddingStore.query(testCase.query);
    const denseFixed = denseSearch(
      queryVector,
      fixedMatrix,
      embeddingStore.dimensions,
      fixed,
      allowed,
      CANDIDATE_SIZE,
    );
    variants.dense_fixed.push(evaluateRanking(testCase, denseFixed, fixed));

    const bm25Fixed = fixedBm25.search(testCase.query, allowed, CANDIDATE_SIZE);
    const hybridFixed = rrfFuse([bm25Fixed, denseFixed]);
    variants.hybrid_fixed.push(evaluateRanking(testCase, hybridFixed, fixed));

    const denseSemantic = denseSearch(
      queryVector,
      semanticMatrix,
      embeddingStore.dimensions,
      semantic,
      allowed,
      CANDIDATE_SIZE,
    );
    const bm25Semantic = semanticBm25.search(testCase.query, allowed, CANDIDATE_SIZE);
    const hierarchical = rrfFuse([bm25Semantic, denseSemantic]);
    variants.hybrid_hierarchical.push(
      evaluateRanking(testCase, hierarchical, semantic),
    );

    const plan = plans[index];
    const subRankings = [];
    for (const subQuery of plan.queries) {
      const subVector = await embeddingStore.query(subQuery);
      const subDense = denseSearch(
        subVector,
        semanticMatrix,
        embeddingStore.dimensions,
        semantic,
        allowed,
        CANDIDATE_SIZE,
      );
      const subBm25 = semanticBm25.search(subQuery, allowed, CANDIDATE_SIZE);
      subRankings.push(rrfFuse([subBm25, subDense]));
    }
    let candidates =
      subRankings.length === 1 ? subRankings[0] : mergeSubQueryResults(subRankings);
    if (plan.path === "TREE") candidates = expandSectionSiblings(candidates, semantic);
    let iterations = 1;
    const assessment = queryCoverage(testCase.query, candidates, semantic);
    if (plan.path === "DEEP" && assessment.coverage < 0.62 && assessment.missing.length) {
      const gapQuery = `${testCase.query} ${assessment.missing.slice(0, 4).join(" ")}`;
      const gapVector = await embeddingStore.query(gapQuery);
      const gapDense = denseSearch(
        gapVector,
        semanticMatrix,
        embeddingStore.dimensions,
        semantic,
        allowed,
        CANDIDATE_SIZE,
      );
      const gapBm25 = semanticBm25.search(gapQuery, allowed, CANDIDATE_SIZE);
      candidates = mergeSubQueryResults([
        candidates,
        rrfFuse([gapBm25, gapDense]),
      ]);
      iterations = 2;
    }
    const routedChunks = plan.path === "HYBRID" ? fixed : semantic;
    const routedCandidates = plan.path === "HYBRID" ? hybridFixed : candidates;
    agenticCandidates.push({
      candidates: routedCandidates,
      chunks: routedChunks,
    });
    variants.agentic.push(
      evaluateRanking(
        testCase,
        selectEvidence(routedCandidates, routedChunks, plan.path),
        routedChunks,
      ),
    );
    const routedAssessment = queryCoverage(
      testCase.query,
      routedCandidates,
      routedChunks,
    );
    planDetails.push({
      id: testCase.id,
      category: testCase.category,
      retrievalPath: plan.path,
      subQueries: plan.queries,
      iterations,
      evidenceCoverage: round(routedAssessment.coverage),
    });
    if ((index + 1) % 10 === 0 || index + 1 === cases.length) {
      console.log(`[retrieval] ${index + 1}/${cases.length}`);
    }
  }

  console.log(`[reranker] loading ${options.rerankerModel}`);
  const rerankerTokenizer = await AutoTokenizer.from_pretrained(options.rerankerModel);
  const rerankerModel = await AutoModelForSequenceClassification.from_pretrained(
    options.rerankerModel,
    { dtype: RERANKER_DTYPE },
  );
  const reranker = new CrossEncoder(rerankerTokenizer, rerankerModel, semantic);
  for (let index = 0; index < cases.length; index += 1) {
    const routed = agenticCandidates[index];
    const ranked =
      plans[index].path === "DEEP"
        ? await reranker.rerank(
            cases[index].query,
            routed.candidates,
            RERANK_SIZE,
          )
        : routed.candidates;
    const evidence = selectEvidence(
      ranked,
      routed.chunks,
      plans[index].path,
    );
    variants.agentic_rerank.push(
      evaluateRanking(cases[index], evidence, routed.chunks),
    );
    if ((index + 1) % 10 === 0 || index + 1 === cases.length) {
      console.log(`[reranker] ${index + 1}/${cases.length}`);
    }
  }

  for (const results of Object.values(variants)) {
    results.forEach((result) => {
      result.answerCorrect = null;
    });
  }
  if (options.generateAnswers) {
    const generator = await loadGenerator(options.generatorModel);
    await generateAnswers(generator, cases, variants.dense_fixed, "dense_fixed");
    await generateAnswers(generator, cases, variants.agentic_rerank, "agentic_rerank");
  }

  const summaries = Object.fromEntries(
    Object.entries(variants).map(([name, results]) => [name, summarize(results)]),
  );
  const report = {
    schemaVersion: 1,
    generatedAtUtc: new Date().toISOString(),
    dataset: path.basename(options.dataset),
    datasetPath: options.dataset,
    caseCount: cases.length,
    documentCount: documents.length,
    chunkCounts: { fixed: fixed.length, semantic: semantic.length },
    methodology: {
      seed: SEED,
      topK: TOP_K,
      candidateSize: CANDIDATE_SIZE,
      rerankSize: RERANK_SIZE,
      indexRouting:
        "HYBRID uses the flat fixed-chunk index; TREE/DEEP use the hierarchical semantic-chunk index.",
      rerankerPolicy: "Apply Cross-Encoder only to DEEP plans; retain RRF order for HYBRID/TREE.",
      rrfRankConstant: RRF_K,
      chunkSizeChars: CHUNK_SIZE,
      sectionSizeChars: SECTION_SIZE,
      answerJudge:
        "Generated answer contains at least 60% of annotated keywords; NO_ANSWER requires INSUFFICIENT_EVIDENCE.",
      evidenceAnswerableJudge:
        "Top-5 evidence contains at least 60% of annotated answer keywords.",
      confidenceInterval:
        "Paired bootstrap over cases, fixed seed, 5,000 resamples.",
    },
    models: {
      embedding: { id: options.embeddingModel, dtype: EMBEDDING_DTYPE },
      reranker: { id: options.rerankerModel, dtype: RERANKER_DTYPE },
      generator: options.generateAnswers
        ? { id: options.generatorModel, dtype: "q4" }
        : null,
    },
    hardware: {
      platform: `${os.platform()} ${os.release()} ${os.arch()}`,
      cpu: os.cpus()[0]?.model ?? "unknown",
      logicalCores: os.cpus().length,
      totalMemoryGiB: round(os.totalmem() / 1024 ** 3, 1),
      node: process.version,
    },
    variants: summaries,
    finalVsBaseline: compareVariants(
      variants.dense_fixed,
      variants.agentic_rerank,
    ),
    routeDistribution: Object.fromEntries(
      ["HYBRID", "TREE", "DEEP"].map((route) => [
        route,
        planDetails.filter((plan) => plan.retrievalPath === route).length,
      ]),
    ),
    plans: planDetails,
  };
  fs.mkdirSync(options.output, { recursive: true });
  writeJson(path.join(options.output, "report.json"), report);
  for (const [name, results] of Object.entries(variants)) {
    writeJson(path.join(options.output, `${name}.cases.json`), results);
  }
  console.log(JSON.stringify(report, null, 2));
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
