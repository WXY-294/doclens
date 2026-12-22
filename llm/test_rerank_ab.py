import unittest
from pathlib import Path

from llm.rerank_ab import (
    Candidate,
    EvalCase,
    build_messages,
    coerce_ranking,
    load_eval_cases,
    parse_ranking_response,
    ranking_metrics,
    parse_search_output,
    shuffle_candidates,
)

ROOT = Path(__file__).resolve().parent.parent

SAMPLE_SEARCH_OUTPUT = r"""
查询: BM25 的 k1 参数应该设多少
语料: 8 篇文档 / 338 个块 | 策略=RECURSIVE
────────────────────────────────────────────────────────────────────────────────────────────────
[1] BM25 算法详解                           score=0.4317  (C:\tmp\doclens\corpus\bm25.md)
     k1 与 b 的默认值（1.5 与 0.75）在多数场景下已经接近最优，不建议在项目早期花时间调这两个参数。

[2] 向量检索与混合检索                           score=0.2555  (C:\tmp\doclens\corpus\vector-retrieval.md)
     BM25 失效场景：用户问"怎么让模型少说胡话"，文档里写的是"降低大模型幻觉的方法"。
"""


class SearchOutputTests(unittest.TestCase):
    def test_parse_search_output(self):
        candidates = parse_search_output(SAMPLE_SEARCH_OUTPUT)
        self.assertEqual([c.doc_id for c in candidates], ["bm25.md", "vector-retrieval.md"])
        self.assertEqual(candidates[0].title, "BM25 算法详解")
        self.assertAlmostEqual(candidates[1].score, 0.2555)
        self.assertIn("k1", candidates[0].snippet)
        self.assertIn("BM25 失效场景", candidates[1].snippet)

    def test_parse_search_output_deduplicates_by_doc(self):
        candidates = parse_search_output(SAMPLE_SEARCH_OUTPUT + SAMPLE_SEARCH_OUTPUT)
        self.assertEqual([c.doc_id for c in candidates], ["bm25.md", "vector-retrieval.md"])


class EvalCaseTests(unittest.TestCase):
    def test_load_eval_cases_excludes_no_answer(self):
        cases = load_eval_cases(ROOT / "eval" / "cases.tsv")
        self.assertEqual(len(cases), 47)
        self.assertEqual(cases[0].id, "q001")
        self.assertEqual(cases[0].relevant, "bm25.md")
        self.assertFalse(any(case.relevant == "" for case in cases))


class RankingTests(unittest.TestCase):
    def test_metrics(self):
        metrics = ranking_metrics(["a", "b", "c"], "c")
        self.assertEqual(metrics["rank"], 3)
        self.assertEqual(metrics["recall@5"], 1.0)
        self.assertAlmostEqual(metrics["mrr@5"], 1 / 3)
        self.assertAlmostEqual(metrics["ndcg@10"], 1 / 2.0)
        missing = ranking_metrics(["a", "b"], "c")
        self.assertIsNone(missing["rank"])
        self.assertEqual(missing["ndcg@10"], 0.0)

    def test_parse_ranking_json_and_fences(self):
        self.assertEqual(parse_ranking_response('{"ranking": ["a", "b"]}'), ["a", "b"])
        self.assertEqual(
            parse_ranking_response('```json\n{"ranking": ["b", "a"]}\n```'), ["b", "a"]
        )
        self.assertIsNone(parse_ranking_response("not json"))
        self.assertIsNone(parse_ranking_response('{"other": ["a"]}'))

    def test_coerce_ranking(self):
        ranking, missing, unknown = coerce_ranking(
            ["b", "x", "b"], ["a", "b", "c"]
        )
        self.assertEqual(ranking, ["b", "a", "c"])
        self.assertEqual(missing, 2)
        self.assertEqual(unknown, 1)

    def test_prompt_order_is_shuffled_deterministically(self):
        case = EvalCase("q001", "query", "a.md", "类别")
        candidates = [
            Candidate("a.md", "A", 1.0, "a"),
            Candidate("b.md", "B", 2.0, "b"),
            Candidate("c.md", "C", 3.0, "c"),
        ]
        first = shuffle_candidates(case, candidates)
        second = shuffle_candidates(case, candidates)
        self.assertEqual([c.doc_id for c in first], [c.doc_id for c in second])
        self.assertNotIn("ground truth", " ".join(m["content"] for m in build_messages(case, first)))


if __name__ == "__main__":
    unittest.main()
