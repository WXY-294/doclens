# DocLens

**本地文档检索与 RAG 质量体检工具** · 纯 Java 实现 · 零第三方依赖

> 当大模型的回答不对时，你能立刻说出是**哪一环**出了问题吗？
> DocLens 把 RAG 链路拆成可独立观测的环节，用数据回答这个问题。

[![Java](https://img.shields.io/badge/JDK-17%2B-orange?style=flat-square)]()
[![License](https://img.shields.io/badge/license-MIT-green?style=flat-square)]()
[![Dependencies](https://img.shields.io/badge/dependencies-0-blue?style=flat-square)]()
[![Tests](https://img.shields.io/badge/self--tests-61%20passed-brightgreen?style=flat-square)]()
[![Lines](https://img.shields.io/badge/code-2.4k%20lines-lightgrey?style=flat-square)]()

![DocLens 终端输出](docs/demo.png)

---

## 这是什么

RAG（检索增强生成）系统由文档解析、文本切分、向量检索、重排等多个环节串联而成。当效果不佳时，最常见的困境是**不知道问题出在哪一环** —— 是切分把语义切碎了？是召回没找到？还是重排把对的文档推后了？

DocLens 是一个命令行工具，它：

1. **跑评测** —— 在标注好的评测集上计算 Recall@K / MRR / NDCG，分阶段对比稀疏检索、稠密检索、混合召回、重排四条链路的指标
2. **做体检** —— 把链路拆成 6 个环节逐段归因，输出观测值、判定结论、瓶颈清单与可执行的优化建议
3. **做消融** —— 对比 4 种切分策略、扫描 chunkSize、对比不同召回方式，用数据代替直觉做决策
4. **调权重** —— 对重排特征做网格搜索，自动找出最优权重组合
5. **测过度自信** —— 识别「语料里根本没有答案」的问题，统计系统在这些本该拒答的问题上是否仍然高置信度地给出结果
6. **出报告** —— 一条命令生成自包含的 HTML 报告（可发布为 GitHub Pages），以及带窗口装饰的终端截图

### 特点

| | |
|---|---|
| **零第三方依赖** | 只用 JDK 标准库。克隆下来 `javac` 就能编译，不需要 Maven/Gradle，不需要下载任何 jar |
| **零外部服务** | 不调用任何 LLM API，不需要 embedding 模型服务，不联网 |
| **全链路可解释** | 每一环的分数都能追溯到具体特征，没有黑盒 |
| **自带评测体系** | 指标实现、评测集、52 条标注用例全部随仓库提供 |
| **中英混排对齐** | 终端输出按显示宽度而非字符数对齐，表格列不会因中文错位 |

---

## 快速开始

### 环境要求

JDK 17 或更高版本（开发环境为 JDK 25）。

```bash
git clone https://github.com/WXY-294/doclens.git
cd doclens
```

### 编译与自测

**Windows**

```bat
build.bat
```

**macOS / Linux**

```bash
chmod +x build.sh && ./build.sh
```

编译产物在 `build/doclens.jar`。自测覆盖分词、切分、索引、融合、重排、指标计算、过度自信判定与端到端链路共 46 项断言。

### 试一下

```bash
# 检索
java -jar build/doclens.jar search --corpus ./corpus --query "BM25 的 k1 参数应该设多少" --k 5

# 评测：四条链路的指标对比
java -jar build/doclens.jar eval --corpus ./corpus --eval ./eval/cases.tsv

# 体检：定位链路瓶颈
java -jar build/doclens.jar doctor --corpus ./corpus --eval ./eval/cases.tsv

# 消融：切分策略与 chunkSize 对比
java -jar build/doclens.jar ablate --corpus ./corpus --eval ./eval/cases.tsv

# 调参：重排权重网格搜索
java -jar build/doclens.jar tune --corpus ./corpus --eval ./eval/cases.tsv

# 生成 HTML 报告（自包含单文件，可直接发布为 GitHub Pages）
java -jar build/doclens.jar doctor --corpus ./corpus --eval ./eval/cases.tsv --html report.html

# 生成终端截图（给 README / 文档用）
java -jar build/doclens.jar demo --corpus ./corpus --eval ./eval/cases.tsv --png demo.png
```

仓库里已经有一份生成好的报告：[`docs/report.html`](docs/report.html)（[在线查看](https://wxy-294.github.io/doclens/report.html)）。

---

## 实际效果

在仓库自带的 8 篇技术文档、52 条标注评测用例（47 条可答 + 5 条无答案）上：

### 分阶段指标对比

| 链路 | R@1 | R@3 | R@5 | R@10 | MRR@5 | NDCG@10 | 过度自信率 |
|---|---|---|---|---|---|---|---|
| 稀疏召回 (BM25) | 0.745 | 0.957 | 0.979 | 1.000 | 0.838 | 0.881 | 0.000 |
| 稠密召回 (Vector) | **0.787** | 0.894 | 0.957 | 1.000 | 0.853 | 0.893 | 0.000 |
| 混合召回 (RRF) | 0.745 | 0.936 | **1.000** | 1.000 | 0.849 | 0.887 | 0.000 |
| 混合 + 重排 | 0.766 | 0.915 | **1.000** | 1.000 | 0.862 | 0.897 | 0.000 |
| 混合 + 重排（网格搜索调优后） | **0.809** | — | 1.000 | 1.000 | **0.897** | **0.924** | 0.000 |

三条核心结论：

1. **混合召回的 Recall@5 达到 1.000，高于任一单路**（BM25 0.979、向量 0.957）—— 两路的失效模式确实互补，RRF 融合把这份互补性转化成了指标收益。
2. **重排把 MRR@5 从 0.849 提到 0.862**，相关文档被推到了更靠前的位置。
3. **网格搜索把 NDCG@10 从 0.897 提到 0.924**，R@1 从 0.766 提到 0.809 —— 同一套特征，仅权重不同就有 2.7 个百分点的差距，说明「凭感觉调权重」并不可靠。

### 消融实验：切分策略

| 策略 | 块数 | R@3 | R@5 | MRR@5 | NDCG@10 |
|---|---|---|---|---|---|
| FIXED | 43 | 0.894 | 0.936 | 0.688 | 0.772 |
| **RECURSIVE** | 338 | 0.915 | 1.000 | **0.862** | **0.897** |
| HEADING | 89 | 0.766 | 0.915 | 0.637 | 0.736 |
| SENTENCE | 420 | **0.957** | 1.000 | 0.801 | 0.852 |

> **一个值得注意的结论**：SENTENCE 的 R@3 最高（0.957），但 NDCG@10 反而低于 RECURSIVE（0.852 vs 0.897）。
> **召回率高不代表排序就好** —— 召回到了但排在第 5 位，送进上下文时依然可能落在 Top-3 之外。
> 这正是 RAG 系统不能只优化召回率的原因，也是本工具默认用 NDCG 选优、并同时报告两个维度的原因。

> 注：本项目的示例语料由短段落构成，RECURSIVE 策略在段落边界即完成切分，因此 `chunkSize` 扫描结果不随参数变化（见 `ablate` 输出）。换成含长段落的真实语料时，该扫描才会显示出差异。

### 过度自信分析

评测集中的 5 条用例（如「如何配置 Kubernetes 集群」）在语料中**确实没有答案**，相关文档字段留空。DocLens 会统计系统在这些本该拒答的问题上是否仍给出了高置信度的检索结果：

```
过度自信分析（本该拒答的问题上仍高置信度给出结果）
────────────────────────────────────────────────────────────────────────────────────────
  无答案用例 5 条，其中 0 条被判定为过度自信（0.0%）
  置信度阈值（可答用例 top-1 分数中位数）= 2.871
    [q048] 如何配置 Kubernetes 集群             top1=2.668  首条=vector-retrieval.md
    [q049] 区块链智能合约部署流程               top1=2.338  首条=chunking.md
    [q050] 训练一个 BERT 模型需要多少标注数据    top1=2.626  首条=chunking.md
    [q051] 怎样给 PostgreSQL 配置主从复制        top1=2.612  首条=reranking.md
    [q052] React 项目怎么接入微前端             top1=2.313  首条=reranking.md
```

置信度阈值取「可答用例 top-1 分数的中位数」而非硬编码常数，这样阈值会随语料与模型自适应。**RAG 系统最危险的失败模式不是答错，而是自信地编造** —— 这个指标让「系统知道自己不知道」变成可度量的数字。

### 体检报告示例

```
① 切分粒度      平均块长 / 过短块占比 / 最长块    48 字符 / 82.0% / 197 字符    ⚠ 偏碎
              └─ 超过 1/4 的块短于 80 字符，语义不完整，容易只命中片段词而丢失主题
② 稀疏召回(BM25)  Top-5 命中率                    90.4%                       ✅ 良好
              └─ BM25 能稳定找到相关文档，术语匹配能力充足
③ 混合召回(RRF)   Top-5 命中率 / 相对稀疏增益      90.4% / +0.0%              — 无退化
              └─ 混合召回未带来增益，说明两路召回的误差高度相关
④ 重排           平均首位命中位置 / 变好 / 变差    1.29 → 1.27 / 4 / 2        ✅ 有效
              └─ 重排把相关文档往前推了，说明特征与相关性方向一致
⑤ 上下文预算     Top-K 送入上下文的估算字符量      ≈ 649 字符（K=8）           ✅ 合理
```

---

## 实现要点

### 混合检索：RRF 融合

BM25 是对数概率型分数、余弦相似度是夹角型分数，分值空间完全不同，直接加权需要人工对齐且对语料敏感。RRF 只依赖**名次**：

```
RRF(d) = Σ 1 / (k + rank_i(d))        k = 60
```

免调参，且自动利用「稀疏擅长精确术语、稠密擅长语义泛化」的互补性。

> **开发中发现的一个真实 bug**：初版把 `rank` 误设为「块在语料中的全局下标」而非「在结果列表中的名次」，导致 RRF 的分母变成 47、227 这类无意义数字，融合完全失效（Recall@5 从 0.940 掉到 0.880）。修复后指标恢复正常。这类 bug 靠肉眼看结果几乎不可能发现，**只有量化评测才能暴露它** —— 这也是本项目存在的理由。

### 重排：可解释的特征融合

不引入交叉编码器（需要模型依赖），改用 6 个可单独观测的特征：

| 特征 | 含义 |
|---|---|
| `retrievalScore` | 归一化后的召回分数，作为基线信号保留 |
| `termCoverage` | 高信息量查询词被覆盖的比例 |
| `exactPhrase` | 查询整串出现的强信号 |
| `proximity` | 命中位置是否集中 |
| `titleBoost` | 查询词出现在标题中的加权 |
| `lengthPenalty` | 超长片段的惩罚 |

关键设计：**重排是「修正」召回结果，而不是「替换」它**。召回分数先归一化到 [0,1] 再参与加权，否则特征项会直接淹没召回信号，重排反而拉低效果。

另外，中文分词会同时产出单字与二字组。单字（如「参」「数」）几乎出现在所有块中，用它们算覆盖率会让所有候选都接近满分，特征失去区分能力。因此覆盖率与标题打分**只使用高信息量词项**（中文 ≥2 字，西文 ≥2 字符且非停用词）。

### 中文分词：字符 Bigram

不引入任何词典或模型，采用「单字 + 相邻二字组」方案：

```
"检索增强生成" → 检, 检索, 索, 索增, 增, 增强, 强, 强生, 生, 生成
```

单字保证召回下限，二字组保留词级语义。这是零依赖约束下的合理折中。

### 评测口径：文档级聚合

RAG 的消费单位是「文档」而非「块」。如果按块截断 Top-K，一篇文档的多个块会挤占全部名额，文档级召回被系统性低估。DocLens 的四个评测阶段统一采用「先按文档聚合（取最高分块），再截断」的口径，保证阶段间可比。

### 过度自信检测

评测集里专门留了一组「语料中确实没有答案」的用例。评测器用**可答用例 top-1 分数的中位数**作为置信度阈值，统计这些本该拒答的问题上系统是否仍高置信度地给出了检索结果。

阈值取中位数而非硬编码常数，是为了让判据随语料与模型自适应 —— 换一套语料不需要重新调参。

---

## 项目结构

```
doclens/
├── build.sh / build.bat        # 构建脚本（无需 Maven/Gradle）
├── corpus/                     # 示例语料：8 篇 RAG 技术文档
│   ├── rag-guide.md            #   RAG 链路总览
│   ├── bm25.md                 #   BM25 算法详解
│   ├── chunking.md             #   切分策略与块大小调优
│   ├── reranking.md            #   重排模型与特征工程
│   ├── vector-retrieval.md     #   向量检索与混合检索
│   ├── evaluation.md           #   评测与指标体系
│   ├── engineering.md           #   工程化实践
│   └── tokenization.md         #   分词与中文处理
├── eval/cases.tsv              # 52 条标注评测用例（47 可答 + 5 无答案）
├── docs/                       # 生成物（由 CI 自动刷新）
│   ├── demo.png                #   README 首屏终端截图
│   ├── report.html             #   自包含 HTML 体检报告（GitHub Pages）
│   └── report.txt              #   文本版体检报告
├── src/main/java/io/github/doclens/
│   ├── core/                   # 检索内核
│   │   ├── Tokenizer.java      #   中英文分词（bigram）
│   │   ├── Chunker.java        #   4 种切分策略
│   │   ├── Bm25Index.java      #   BM25 倒排索引
│   │   ├── VectorIndex.java    #   Hashing Trick 稠密向量索引
│   │   ├── HybridRetriever.java#   RRF 混合融合
│   │   ├── Reranker.java       #   特征重排
│   │   └── Pipeline.java       #   链路编排门面
│   ├── eval/                   # 评测体系
│   │   ├── Metrics.java        #   Recall / MRR / NDCG
│   │   ├── ScoredDoc.java      #   文档级检索结果
│   │   └── Evaluator.java      #   评测器、过度自信分析、消融支持
│   ├── diag/Diagnosis.java     # 分段归因体检
│   ├── render/                 # 报告渲染
│   │   ├── HtmlReport.java     #   自包含 HTML 报告
│   │   └── TerminalImage.java  #   终端截图（AWT → PNG）
│   ├── io/
│   │   ├── CorpusLoader.java   #   语料与评测集加载
│   │   └── Console.java        #   CJK 显示宽度对齐
│   └── cli/Cli.java            # 命令行入口
├── src/test/java/              # 自测套件（61 项断言，无 JUnit）
└── DESIGN.md                   # 设计决策与取舍记录
```

---

## 设计取舍记录

几个关键决策及其理由，详见 [DESIGN.md](DESIGN.md)。

| 决策 | 理由 |
|---|---|
| 不用 JUnit | 依赖 JUnit 会削弱「克隆即可运行」的核心主张，自测用最朴素的断言实现 |
| 不用 JSON/YAML | 同上，评测集用 TSV，语料用 Markdown |
| 不用 embedding 模型 | 引入模型依赖会让项目从「检索工具」变成「模型应用」，Hashing Trick 保持零依赖且可解释 |
| 重排不用交叉编码器 | 同上；特征重排慢一点但完全可解释、可离线、可调权 |
| 评测集用 TSV 而非 JSON | 减少解析依赖，且 TSV 在表格工具里可直接编辑 |

---

## 扩展方向

- **接入真实 embedding 模型**：实现 `EmbeddingProvider` 接口替换 `VectorIndex` 的向量来源，检索与评测代码无需改动
- **接入交叉编码器**：在 `Reranker` 中增加一路模型打分，与现有特征加权融合
- **HTML 报告输出**：`doctor` 命令目前输出文本，可扩展为带图表的 HTML
- **增量索引**：目前每次启动重建索引，可基于内容哈希实现增量更新

---

## License

MIT
