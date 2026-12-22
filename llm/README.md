# 真实模型重排实验

这个目录回答一个 DocLens 原来没有验证的问题：

> 在同一个候选集上，真实 LLM 的重排能不能超过手工特征重排？

它不修改 DocLens 的离线核心。Java 工具依然不调用模型；这里只是把同一批候选文档交给真实模型重排，和
DocLens 自带的混合召回、特征重排做对照。

## 方法

- **数据**：`eval/cases.tsv` 的 47 条可答用例；5 条无答案用例不参与排序指标。
- **候选集**：对每个查询，Java 的混合召回（`--rerank false --k 10`）返回 8 篇文档。三套排序使用**同一候选集**。
- **两个基线**：混合召回的原顺序；DocLens 特征重排的顺序（`--rerank true`）。
- **LLM 输入**：查询、候选文档 id、标题，以及混合召回返回的 top chunk 摘录（最多 300 字）。
  候选按 `random.Random("doclens-llm-rerank|" + case_id)` 固定打乱，避免把召回顺序当成提示。
- **输出格式**：固定 system prompt 要求只返回 `{"ranking": [...]}`；使用 API 的 JSON mode。
- **模型与预算**：DeepSeek-flash，temperature 0，3 次重复，`max_tokens=2048`。
  DeepSeek-flash 会把推理 token 计入输出预算，预算过低会截断 JSON，因此这里给足空间。
- **指标**：Recall@5、MRR@5、NDCG@10，与 DocLens Java 评测器相同的文档级口径。

## 结果

结果文件来自运行 `doclens-llm-rerank-20261223`。

| 排序 | Recall@5 | MRR@5 | NDCG@10 |
|---|---:|---:|---:|
| 混合召回 (RRF) | 100.0% | 0.849 | 0.887 |
| 特征重排 | 100.0% | 0.862 | 0.897 |
| LLM 重排 | 100.0% ± 0.0 | 0.911 ± 0.006 | 0.934 ± 0.005 |

LLM 重排把 MRR@5 从 0.862 提升到 0.911，把 NDCG@10 从 0.897 提升到 0.934。
3 次重复共 141 次调用，缺失 id、未知 id 与解析失败均为 0；总计 144,375 tokens。
两组基线数字与主 README 的 Java 评测结果一致。

分类 NDCG@10：

| 查询类型 | 用例数 | 混合召回 | 特征重排 | LLM 重排 |
|---|---:|---:|---:|---:|
| 多条件型 | 4 | 0.765 | 0.765 | 0.908 ± 0.000 |
| 术语精确型 | 22 | 0.862 | 0.924 | 0.955 ± 0.010 |
| 语义泛化型 | 21 | 0.938 | 0.893 | 0.917 ± 0.000 |

提升最大的是多条件型（特征重排 0.765 → LLM 0.908），但这一类只有 4 条用例；
这张分类表适合作为后续扩样本的方向，不应单独当成结论。

原始逐查询结果（含 prompt、候选、模型返回和 token 用量）在
[`results/doclens-llm-rerank-20261223.jsonl`](results/doclens-llm-rerank-20261223.jsonl)，
聚合结果在 [`results/doclens-llm-rerank-20261223.summary.json`](results/doclens-llm-rerank-20261223.summary.json)。

## 运行

需要 JDK 17+（先编出 jar）、Python 3.10+ 和一个支持 JSON mode 的 OpenAI 兼容端点。

```bash
./build.sh
python llm/rerank_ab.py --key-file /path/to/deepseek_api_key.txt --repeats 3
```

`--workers` 控制并发（默认 6）；`--case-ids q001,q007` 可以做小样本冒烟；
`--snippet` 控制给模型的摘录长度；`--model` 可以换模型。脚本只使用 Python 标准库，
API key 不会写入结果文件。

离线测试（不调用 API）：

```bash
python -m unittest llm.test_rerank_ab -v
```

## 边界

- 8 篇自建技术文档、47 条自建标注；结论只适用于这套小语料。
- 候选集固定为混合召回返回的 8 篇文档；这里测的是**重排**，不是端到端召回改进。
- LLM 只看到一篇文档的标题和 top chunk 摘录；特征重排可以看到多块信息，因此两边信息并不完全对等。
- 只测了一个模型、一个 prompt；3 次重复只能给出粗略的方差。
- 这类实验适合展示真实模型接入和评测方法，不是生产级 reranker benchmark。
