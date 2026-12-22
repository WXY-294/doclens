# DocLens

**本地 RAG 检索质量体检工具** · 分阶段评测 · 分段归因 · 消融调优

> 当大模型的回答不对时，你能立刻说出是**哪一环**出了问题吗？
> DocLens 把 RAG 检索链路拆成可独立观测的环节，用数据回答这个问题。

[![CI](https://github.com/WXY-294/doclens/actions/workflows/ci.yml/badge.svg)](https://github.com/WXY-294/doclens/actions/workflows/ci.yml)
[![License](https://img.shields.io/badge/license-MIT-green?style=flat-square)](LICENSE)

**English:** an offline CLI that scores and diagnoses a RAG retrieval pipeline stage by stage — chunking, BM25, hashing-vector retrieval, RRF fusion and reranking. An optional harness compares a real-LLM reranker against the handcrafted one.

![DocLens 终端输出](docs/demo.png)

---

## 它解决什么

RAG 系统由文档解析、切分、召回、融合、重排串联而成。效果不好时，最常见的困境是
**不知道问题出在哪一环**：切分把语义切碎了？召回没找到？融合没带来增益？还是重排把对的文档推后了？

DocLens 是一个只依赖 JDK 的命令行工具：

1. **跑评测**：在标注集上计算 Recall@K / MRR / NDCG，逐阶段对比 BM25、哈希向量、RRF 混合与重排
2. **做体检**：把链路拆成 6 个环节，输出观测值、判定结论、瓶颈与可执行的优化建议
3. **做消融**：对比 4 种切分策略、扫描 chunkSize、对比召回方式
4. **调权重**：对重排特征做网格搜索，自动找最优权重组合
5. **测过度自信**：统计系统在「语料中没有答案」的问题上是否仍高置信度地给出结果
6. **出报告**：生成自包含 HTML 报告与终端截图

核心评测不调用 LLM，也不需要 embedding 服务，可完全离线复现。自测 61 项，语料与 52 条标注用例随仓库提供。
另有一个可选的**真实 LLM 重排实验**（`llm/`）；它需要 API key，不影响离线核心。

> 这是一个**检索评测工具**，不包含生成模型。示例结果来自自建的 8 篇技术文档，用于比较不同检索方案，
> 不是公开 benchmark 上的结论；接入真实语料后再做最终判断。设计取舍见 [DESIGN.md](DESIGN.md)。

---

## 快速开始

需要 JDK 17 或更高版本。

```bash
git clone https://github.com/WXY-294/doclens.git
cd doclens
```

Windows 用 `build.bat`，macOS / Linux 用：

```bash
chmod +x build.sh && ./build.sh
```

构建脚本会编译、打包、运行 61 项自测，产物在 `build/doclens.jar`。

```bash
# 检索
java -jar build/doclens.jar search --corpus ./corpus --query "BM25 的 k1 参数应该设多少" --k 5

# 分阶段指标对比
java -jar build/doclens.jar eval --corpus ./corpus --eval ./eval/cases.tsv

# 分段体检（6 个环节）
java -jar build/doclens.jar doctor --corpus ./corpus --eval ./eval/cases.tsv

# 切分策略消融
java -jar build/doclens.jar ablate --corpus ./corpus --eval ./eval/cases.tsv

# 重排权重网格搜索
java -jar build/doclens.jar tune --corpus ./corpus --eval ./eval/cases.tsv

# 生成自包含 HTML 报告
java -jar build/doclens.jar doctor --corpus ./corpus --eval ./eval/cases.tsv --html report.html
```

仓库自带一份生成好的报告：[`docs/report.html`](docs/report.html)（[在线查看](https://wxy-294.github.io/doclens/report.html)）。

---

## 示例结果

语料：8 篇 RAG 技术文档。标注集：52 条用例（47 条可答 + 5 条无答案）。

### 分阶段对比

| 链路 | R@1 | R@3 | R@5 | R@10 | MRR@5 | NDCG@10 |
|---|---:|---:|---:|---:|---:|---:|
| BM25 | 0.745 | 0.957 | 0.979 | 1.000 | 0.838 | 0.881 |
| 哈希向量 (Hashing Trick) | **0.787** | 0.894 | 0.957 | 1.000 | 0.853 | 0.893 |
| RRF 混合 | 0.745 | 0.936 | **1.000** | 1.000 | 0.849 | 0.887 |
| 混合 + 重排 | 0.766 | 0.915 | **1.000** | 1.000 | 0.862 | 0.897 |
| 混合 + 重排（调权后） | **0.809** | — | 1.000 | 1.000 | **0.897** | **0.924** |

在这份语料上可以观察到：

1. RRF 混合把 Recall@5 拉到 1.000（BM25 0.979、哈希向量 0.957），两路召回的失误模式确实有互补。
2. 重排把 MRR@5 从 0.849 提到 0.862；网格搜索把 NDCG@10 从 0.897 提到 0.924。
3. 5 条无答案用例中 0 条被判定为过度自信；阈值取可答用例 top-1 分数的中位数，不写死常数。

### 切分策略消融

| 策略 | 块数 | R@3 | R@5 | MRR@5 | NDCG@10 |
|---|---:|---:|---:|---:|---:|
| FIXED | 43 | 0.894 | 0.936 | 0.688 | 0.772 |
| **RECURSIVE** | 338 | 0.915 | 1.000 | **0.862** | **0.897** |
| HEADING | 89 | 0.766 | 0.915 | 0.637 | 0.736 |
| SENTENCE | 420 | **0.957** | 1.000 | 0.801 | 0.852 |

一个值得注意的现象：SENTENCE 的 R@3 最高，但 NDCG@10 低于 RECURSIVE。
**召回率高不等于排序好** —— 召回到了但排在第 5 位，放进上下文时依然可能落在 Top-3 之外。

> 示例语料段落较短，RECURSIVE 在段落边界就完成切分，因此 chunkSize 扫描在该语料上不敏感；
> 换成含长段落的真实语料时，扫描才会显示出差异。

### 真实 LLM 重排（实验）

在同一组 47 条可答用例、同一组 8 篇候选文档上，用 DeepSeek-flash 重排候选文档
（temperature 0，3 次重复；模型看到标题和 300 字 top-chunk 摘录；候选顺序固定打乱）：

| 排序方式 | Recall@5 | MRR@5 | NDCG@10 |
|---|---:|---:|---:|
| 混合召回 (RRF) | 100.0% | 0.849 | 0.887 |
| 特征重排 | 100.0% | 0.862 | 0.897 |
| **LLM 重排** | **100.0%** | **0.911 ± 0.006** | **0.934 ± 0.005** |

LLM 重排在这套小语料上把 NDCG@10 从 0.897 提升到 0.934，MRR@5 从 0.862 提升到 0.911；
141 次调用没有缺失 id、未知 id 或解析失败。提升最大的是多条件型查询（特征重排 0.765 →
LLM 0.908），但这一类只有 4 条，不能单独当成结论。

这是一个**可选实验**：需要 API key，使用 `llm/rerank_ab.py`，不影响上面的离线核心。
方法、逐查询结果、prompt 和限制见 [`llm/README.md`](llm/README.md)。

---

## 实现要点

| 环节 | 做法 |
|---|---|
| 中文分词 | 不引入词典：单字 + 相邻二字组，单字保证召回下限，bigram 保留词级语义 |
| BM25 | 手写倒排索引与打分，便于逐项验证和做权重实验 |
| 向量召回 | 4096 维 Hashing Trick 词袋向量，定位是**可离线、可解释的基线**，不是语义 embedding |
| 混合检索 | RRF：`RRF(d) = Σ 1 / (k + rank_i(d))`，只依赖名次，免调参 |
| 重排 | 6 个可独立观测的特征（召回分、词覆盖、整串命中、邻近度、标题加权、长度惩罚） |
| 评测口径 | 先按文档聚合（取最高分块）再截断，避免一篇文档的多个块挤占名额 |
| 过度自信 | 用可答用例 top-1 中位数作为阈值，统计无答案用例上的高置信输出 |

开发中实际抓到一个 RRF 口径 bug：初版把「结果列表中的名次」写成了「块在语料中的全局下标」，
融合完全失效而肉眼看结果不易发现，问题由量化评测暴露。详细推导、边界与其余设计取舍都在
[DESIGN.md](DESIGN.md)。

---

## 项目结构

```text
doclens/
├── corpus/            8 篇 RAG 技术文档（示例语料）
├── eval/cases.tsv     52 条标注评测用例（47 可答 + 5 无答案）
├── docs/              demo.png / report.html / report.txt（由 CI 刷新）
├── src/main/java/     core · eval · diag · render · io · cli
├── src/test/java/     SelfTest（61 项）
├── llm/               rerank_ab.py · test_rerank_ab.py · results/
├── build.sh / build.bat
└── DESIGN.md
```

---

## 下一步与边界

- **边界**：只有 8 篇自建文档、52 条自建标注；指标用于方案相对比较。`向量` 是词袋哈希，不是语义 embedding；项目不含生成模块。
- **下一步**：接入真实 embedding，换成公开或业务语料重跑，并增加「检索片段 → 回答质量」的生成侧评测。
  真实 LLM 重排的初步对照见 [`llm/README.md`](llm/README.md)。

相关项目：[MemoryLayer](https://github.com/WXY-294/memorylayer) · [AgentTrace](https://github.com/WXY-294/agenttrace) · [ServeBench](https://github.com/WXY-294/servebench)

## License 与联系

MIT · 联系：[2949719173@qq.com](mailto:2949719173@qq.com)
