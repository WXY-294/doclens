# DocLens LLM reranking

- run: `doclens-llm-rerank-20261223`
- model: `deepseek-flash`
- date (UTC): 2026-12-22T17:54:43Z
- queries: 47, repeats: 3, top-k: 10, snippet: 300

| Ranking | Recall@5 | MRR@5 | NDCG@10 |
|---|---:|---:|---:|
| Hybrid (RRF) | 100.0% | 0.849 | 0.887 |
| Feature rerank | 100.0% | 0.862 | 0.897 |
| LLM rerank | 100.0% ± 0.0 | 0.911 ± 0.006 | 0.934 ± 0.005 |

LLM ranking sees each candidate's id, title and the top retrieved snippet; candidate order is shuffled deterministically. Missing ids are appended in prompt order and unknown ids are ignored.

Category NDCG@10:

| Category | Queries | Hybrid | Feature rerank | LLM |
|---|---:|---:|---:|---:|
| 多条件型 | 4 | 0.765 | 0.765 | 0.908 ± 0.000 |
| 术语精确型 | 22 | 0.862 | 0.924 | 0.955 ± 0.010 |
| 语义泛化型 | 21 | 0.938 | 0.893 | 0.917 ± 0.000 |
