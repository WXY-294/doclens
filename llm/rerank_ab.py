#!/usr/bin/env python3
"""DocLens real-LLM reranking experiment.

The Java DocLens retrieval pipeline supplies a candidate set and two baseline
rankings (hybrid retrieval and the handcrafted feature reranker). An
OpenAI-compatible LLM then reranks the *same* candidate documents using the
title and the top retrieved snippet. The runner reports Recall@5, MRR@5 and
NDCG@10 for all three rankings.

Only the Python standard library is required. The experiment is deliberately
small and reproducible: 47 answerable queries from eval/cases.tsv, a fixed
candidate order shuffle and recorded prompts/responses.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import random
import re
import shutil
import statistics
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Mapping, Sequence

RUNNER_VERSION = "0.1"

SYSTEM_PROMPT = (
    "你是一个检索结果重排器。\n"
    "你会收到一个查询和若干候选文档（id、标题、摘录）。\n"
    "请按文档与查询的相关程度从高到低排序。\n"
    '只返回 JSON：{"ranking": ["文档id", ...]}。'
    "ranking 必须包含所有候选文档 id，每个 id 只出现一次；不要解释。"
)

ITEM_RE = re.compile(
    r"^\[(\d+)\]\s+(.*?)\s+score=([-+0-9.eE]+)\s+\((.*)\)\s*$"
)


class LlmError(RuntimeError):
    """Raised when the model API cannot produce a usable response."""


@dataclass(frozen=True)
class EvalCase:
    id: str
    query: str
    relevant: str
    category: str


@dataclass(frozen=True)
class Candidate:
    doc_id: str
    title: str
    score: float
    snippet: str


# ---------------------------------------------------------------------------
# Corpus / CLI parsing
# ---------------------------------------------------------------------------


def load_eval_cases(path: Path) -> list[EvalCase]:
    """Load answerable cases from DocLens' id|query|relevant_doc_id|category TSV."""
    cases: list[EvalCase] = []
    for raw in path.read_text(encoding="utf-8-sig").splitlines():
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = [part.strip() for part in line.split("|")]
        if len(parts) < 4:
            continue
        case_id, query, relevant, category = parts[:4]
        if not relevant:
            continue  # no-answer cases have no target for a ranking metric
        cases.append(EvalCase(case_id, query, relevant, category))
    return cases


def parse_search_output(text: str) -> list[Candidate]:
    """Parse the human-readable output of `doclens.jar search`."""
    candidates: list[dict[str, Any]] = []
    current: dict[str, Any] | None = None

    def finish() -> None:
        nonlocal current
        if current is not None:
            candidates.append(current)
            current = None

    for raw_line in text.splitlines():
        line = raw_line.rstrip("\r")
        match = ITEM_RE.match(line.strip())
        if match:
            finish()
            path = match.group(4).strip().replace("\\", "/")
            current = {
                "doc_id": os.path.basename(path),
                "title": match.group(2).strip(),
                "score": float(match.group(3)),
                "snippet_lines": [],
            }
            continue
        if current is not None:
            stripped = line.strip()
            if stripped:
                current["snippet_lines"].append(stripped)
    finish()

    result: list[Candidate] = []
    seen: set[str] = set()
    for item in candidates:
        doc_id = str(item["doc_id"])
        if doc_id in seen or not doc_id:
            continue
        seen.add(doc_id)
        result.append(
            Candidate(
                doc_id=doc_id,
                title=str(item["title"]),
                score=float(item["score"]),
                snippet=" ".join(item["snippet_lines"]).strip(),
            )
        )
    return result


def run_search(
    *,
    java: str,
    jar: Path,
    corpus: Path,
    query: str,
    k: int,
    rerank: bool,
    snippet: int,
    timeout: float,
) -> str:
    command = [
        java,
        "-Dfile.encoding=UTF-8",
        "-Dstdout.encoding=UTF-8",
        "-Dstderr.encoding=UTF-8",
        "-jar",
        str(jar),
        "search",
        "--corpus",
        str(corpus),
        "--query",
        query,
        "--k",
        str(k),
        "--rerank",
        "true" if rerank else "false",
        "--snippet",
        str(snippet),
    ]
    completed = subprocess.run(
        command,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout,
    )
    if completed.returncode != 0:
        raise RuntimeError(
            f"DocLens search failed ({completed.returncode}): " + completed.stderr[:400]
        )
    return completed.stdout


# ---------------------------------------------------------------------------
# Prompt / ranking handling
# ---------------------------------------------------------------------------


def shuffle_candidates(case: EvalCase, candidates: Sequence[Candidate]) -> list[Candidate]:
    """Shuffle with a deterministic seed so retrieval order is not a hint."""
    ordered = list(candidates)
    random.Random("doclens-llm-rerank|" + case.id).shuffle(ordered)
    return ordered


def build_messages(
    case: EvalCase, candidates: Sequence[Candidate]
) -> list[dict[str, str]]:
    lines = [f"查询：{case.query}", "", "候选文档（顺序不代表相关性）："]
    for candidate in candidates:
        snippet = " ".join(candidate.snippet.split())
        lines.append(f"- id: {candidate.doc_id}")
        lines.append(f"  标题: {candidate.title}")
        lines.append(f"  摘录: {snippet}")
    lines.append("")
    lines.append(
        '只输出 JSON：{"ranking": ["id", ...]}，ranking 必须包含全部候选 id，'
        "按相关性从高到低排序。"
    )
    return [
        {"role": "system", "content": SYSTEM_PROMPT},
        {"role": "user", "content": "\n".join(lines)},
    ]


def extract_json_object(text: str) -> dict[str, Any] | None:
    text = text.strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*", "", text, flags=re.IGNORECASE)
        text = re.sub(r"\s*```$", "", text)
    try:
        value = json.loads(text)
        return value if isinstance(value, dict) else None
    except json.JSONDecodeError:
        pass
    start = text.find("{")
    end = text.rfind("}")
    if start == -1 or end <= start:
        return None
    try:
        value = json.loads(text[start : end + 1])
    except json.JSONDecodeError:
        return None
    return value if isinstance(value, dict) else None


def parse_ranking_response(text: str) -> list[str] | None:
    payload = extract_json_object(text)
    if payload is None:
        return None
    ranking = payload.get("ranking")
    if not isinstance(ranking, list):
        return None
    return [str(item) for item in ranking if isinstance(item, (str, int))]


def coerce_ranking(
    raw: Sequence[str], candidate_ids: Sequence[str]
) -> tuple[list[str], int, int]:
    """Validate a model ranking against the candidate set.

    Returns (ranking, missing_count, unknown_count). Missing candidates are
    appended in the order they appeared in the prompt; unknown ids are dropped.
    """
    valid = set(candidate_ids)
    seen: set[str] = set()
    ranking: list[str] = []
    unknown = 0
    for doc_id in raw:
        if doc_id not in valid:
            unknown += 1
            continue
        if doc_id in seen:
            continue
        seen.add(doc_id)
        ranking.append(doc_id)
    missing = 0
    for doc_id in candidate_ids:
        if doc_id not in seen:
            missing += 1
            ranking.append(doc_id)
    return ranking, missing, unknown


def ranking_metrics(ranking: Sequence[str], relevant: str) -> dict[str, Any]:
    try:
        rank = list(ranking).index(relevant) + 1
    except ValueError:
        rank = None
    if rank is None:
        recall5 = mrr5 = ndcg10 = 0.0
    else:
        recall5 = 1.0 if rank <= 5 else 0.0
        mrr5 = 1.0 / rank if rank <= 5 else 0.0
        ndcg10 = 1.0 / math.log2(rank + 1) if rank <= 10 else 0.0
    return {
        "rank": rank,
        "recall@5": recall5,
        "mrr@5": mrr5,
        "ndcg@10": ndcg10,
    }


def mean_metrics(rows: Sequence[Mapping[str, Any]]) -> dict[str, float]:
    n = max(1, len(rows))
    return {
        key: sum(float(row[key]) for row in rows) / n
        for key in ("recall@5", "mrr@5", "ndcg@10")
    }


# ---------------------------------------------------------------------------
# API client
# ---------------------------------------------------------------------------


class ChatClient:
    model: str = "unknown"

    def complete(self, messages: list[dict[str, str]]) -> dict[str, Any]:
        raise NotImplementedError


class OpenAiCompatibleClient(ChatClient):
    def __init__(
        self,
        *,
        base_url: str,
        api_key: str,
        model: str,
        timeout: float = 120.0,
        retries: int = 4,
        proxy: str | None = None,
        temperature: float = 0.0,
        max_tokens: int = 2048,
    ) -> None:
        if not api_key:
            raise LlmError("API key is empty")
        self.base_url = base_url.rstrip("/")
        self.endpoint = f"{self.base_url}/chat/completions"
        self.api_key = api_key
        self.model = model
        self.timeout = timeout
        self.retries = retries
        self.temperature = temperature
        self.max_tokens = max_tokens
        self.proxy = proxy

    def complete(self, messages: list[dict[str, str]]) -> dict[str, Any]:
        payload = {
            "model": self.model,
            "messages": messages,
            "temperature": self.temperature,
            "max_tokens": self.max_tokens,
            "response_format": {"type": "json_object"},
        }
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers = {
            "Authorization": f"Bearer {self.api_key}",
            "Content-Type": "application/json",
            "Accept": "application/json",
            "User-Agent": f"doclens-llm-rerank/{RUNNER_VERSION}",
        }
        handlers: list[Any] = []
        if self.proxy:
            handlers.append(
                urllib.request.ProxyHandler({"http": self.proxy, "https": self.proxy})
            )
        else:
            handlers.append(urllib.request.ProxyHandler({}))
        opener = urllib.request.build_opener(*handlers)
        last_error: Exception | None = None
        for attempt in range(self.retries + 1):
            request = urllib.request.Request(
                self.endpoint, data=body, headers=headers, method="POST"
            )
            try:
                with opener.open(request, timeout=self.timeout) as response:
                    raw = response.read().decode("utf-8", errors="replace")
                data = json.loads(raw)
                if "choices" not in data:
                    raise LlmError(f"API response has no choices: {raw[:300]}")
                return data
            except urllib.error.HTTPError as exc:
                error_body = exc.read().decode("utf-8", errors="replace")[:500]
                last_error = LlmError(f"API HTTP {exc.code}: {error_body}")
                if exc.code not in (408, 409, 429) and not (500 <= exc.code < 600):
                    raise last_error from None
            except (urllib.error.URLError, TimeoutError, OSError) as exc:
                last_error = LlmError(f"API request failed: {exc}")
            if attempt < self.retries:
                delay = min(30.0, 2.0 ** attempt)
                print(
                    f"[retry] {last_error}；{delay:.0f}s 后重试 ({attempt + 1}/{self.retries})",
                    file=sys.stderr,
                )
                time.sleep(delay)
        raise last_error if last_error else LlmError("API request failed")


# ---------------------------------------------------------------------------
# Baseline search
# ---------------------------------------------------------------------------


def collect_baselines(
    cases: Sequence[EvalCase],
    *,
    java: str,
    jar: Path,
    corpus: Path,
    k: int,
    snippet: int,
    timeout: float,
) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for index, case in enumerate(cases, 1):
        hybrid_text = run_search(
            java=java,
            jar=jar,
            corpus=corpus,
            query=case.query,
            k=k,
            rerank=False,
            snippet=snippet,
            timeout=timeout,
        )
        reranked_text = run_search(
            java=java,
            jar=jar,
            corpus=corpus,
            query=case.query,
            k=k,
            rerank=True,
            snippet=snippet,
            timeout=timeout,
        )
        hybrid = parse_search_output(hybrid_text)
        reranked = parse_search_output(reranked_text)
        hybrid_ids = [candidate.doc_id for candidate in hybrid]
        hybrid_set = set(hybrid_ids)
        feature_ids = [candidate.doc_id for candidate in reranked if candidate.doc_id in hybrid_set]
        feature_ids += [doc_id for doc_id in hybrid_ids if doc_id not in feature_ids]
        print(
            f"[search {index}/{len(cases)}] {case.id}: "
            f"{len(hybrid_ids)} candidates, relevant_in_candidates={case.relevant in hybrid_set}",
            file=sys.stderr,
        )
        rows.append(
            {
                "case": case,
                "candidates": hybrid,
                "hybrid_ranking": hybrid_ids,
                "feature_ranking": feature_ids,
                "hybrid_metrics": ranking_metrics(hybrid_ids, case.relevant),
                "feature_metrics": ranking_metrics(feature_ids, case.relevant),
                "candidate_count": len(hybrid_ids),
                "relevant_in_candidates": case.relevant in hybrid_set,
                "feature_candidate_set_matches": hybrid_set
                == {candidate.doc_id for candidate in reranked},
            }
        )
    return rows


# ---------------------------------------------------------------------------
# Summary / CLI
# ---------------------------------------------------------------------------


def _mean(values: Sequence[float]) -> float:
    return statistics.mean(values) if values else 0.0


def _stdev(values: Sequence[float]) -> float:
    return statistics.stdev(values) if len(values) > 1 else 0.0


def summarise(
    baselines: Sequence[Mapping[str, Any]],
    episodes: Sequence[Mapping[str, Any]],
    metadata: Mapping[str, Any],
) -> dict[str, Any]:
    cases = [row["case"] for row in baselines]
    baseline_hybrid = mean_metrics([row["hybrid_metrics"] for row in baselines])
    baseline_feature = mean_metrics([row["feature_metrics"] for row in baselines])

    repeats = sorted({int(row["repeat"]) for row in episodes})
    per_repeat = []
    for repeat in repeats:
        subset = [row for row in episodes if int(row["repeat"]) == repeat]
        if subset:
            metrics = mean_metrics([row["metrics"] for row in subset])
            metrics["repeat"] = repeat
            per_repeat.append(metrics)

    llm_mean = {
        key: _mean([float(row[key]) for row in per_repeat])
        for key in ("recall@5", "mrr@5", "ndcg@10")
    }
    llm_stdev = {
        key: _stdev([float(row[key]) for row in per_repeat])
        for key in ("recall@5", "mrr@5", "ndcg@10")
    }

    categories: dict[str, dict[str, Any]] = {}
    for category in sorted({case.category for case in cases}):
        case_rows = [row for row in baselines if row["case"].category == category]
        episode_rows = [row for row in episodes if row["category"] == category]
        category_repeats = sorted({int(row["repeat"]) for row in episode_rows})
        category_llm_values = []
        for repeat in category_repeats:
            subset = [
                row for row in episode_rows if int(row["repeat"]) == repeat
            ]
            if subset:
                category_llm_values.append(mean_metrics([row["metrics"] for row in subset])["ndcg@10"])
        categories[category] = {
            "queries": len(case_rows),
            "hybrid_ndcg@10": mean_metrics([row["hybrid_metrics"] for row in case_rows])["ndcg@10"],
            "feature_ndcg@10": mean_metrics([row["feature_metrics"] for row in case_rows])["ndcg@10"],
            "llm_ndcg@10_mean": _mean(category_llm_values),
            "llm_ndcg@10_stdev": _stdev(category_llm_values),
        }

    return {
        "metadata": dict(metadata),
        "queries": len(cases),
        "baselines": {"hybrid": baseline_hybrid, "feature_rerank": baseline_feature},
        "llm": {
            "mean": llm_mean,
            "stdev": llm_stdev,
            "repeats": len(repeats),
            "per_repeat": per_repeat,
            "coerced": sum(1 for row in episodes if row.get("missing_ids") or row.get("unknown_ids")),
            "invalid_responses": sum(1 for row in episodes if row.get("parse_error")),
        },
        "categories": categories,
        "candidate_counts": {
            "mean": _mean([row["candidate_count"] for row in baselines]),
            "relevant_in_candidates": sum(1 for row in baselines if row["relevant_in_candidates"]),
            "total": len(baselines),
            "feature_candidate_set_matches": sum(
                1 for row in baselines if row["feature_candidate_set_matches"]
            ),
        },
    }


def _fmt_pct(value: float, stdev: float, repeats: int) -> str:
    text = f"{value * 100:.1f}%"
    return text if repeats <= 1 else f"{text} ± {stdev * 100:.1f}"


def summary_markdown(summary: Mapping[str, Any]) -> str:
    meta = summary["metadata"]
    llm = summary["llm"]
    baseline = summary["baselines"]
    lines = [
        "# DocLens LLM reranking",
        "",
        f"- run: `{meta.get('run_id')}`",
        f"- model: `{meta.get('model')}`",
        f"- date (UTC): {meta.get('created_at')}",
        f"- queries: {summary['queries']}, repeats: {meta.get('repeats')}, "
        f"top-k: {meta.get('top_k')}, snippet: {meta.get('snippet')}",
        "",
        "| Ranking | Recall@5 | MRR@5 | NDCG@10 |",
        "|---|---:|---:|---:|",
        "| Hybrid (RRF) | {:.1f}% | {:.3f} | {:.3f} |".format(
            baseline["hybrid"]["recall@5"] * 100,
            baseline["hybrid"]["mrr@5"],
            baseline["hybrid"]["ndcg@10"],
        ),
        "| Feature rerank | {:.1f}% | {:.3f} | {:.3f} |".format(
            baseline["feature_rerank"]["recall@5"] * 100,
            baseline["feature_rerank"]["mrr@5"],
            baseline["feature_rerank"]["ndcg@10"],
        ),
        "| LLM rerank | {} | {} | {} |".format(
            _fmt_pct(llm["mean"]["recall@5"], llm["stdev"]["recall@5"], llm["repeats"]),
            _fmt_metric(llm["mean"]["mrr@5"], llm["stdev"]["mrr@5"], llm["repeats"]),
            _fmt_metric(llm["mean"]["ndcg@10"], llm["stdev"]["ndcg@10"], llm["repeats"]),
        ),
        "",
        "LLM ranking sees each candidate's id, title and the top retrieved snippet; "
        "candidate order is shuffled deterministically. Missing ids are appended "
        "in prompt order and unknown ids are ignored.",
        "",
    ]
    lines.append("Category NDCG@10:")
    lines.append("")
    lines.append("| Category | Queries | Hybrid | Feature rerank | LLM |")
    lines.append("|---|---:|---:|---:|---:|")
    for category, data in summary["categories"].items():
        lines.append(
            "| {} | {} | {:.3f} | {:.3f} | {} |".format(
                category,
                data["queries"],
                data["hybrid_ndcg@10"],
                data["feature_ndcg@10"],
                _fmt_metric(
                    data["llm_ndcg@10_mean"],
                    data["llm_ndcg@10_stdev"],
                    llm["repeats"],
                ),
            )
        )
    return "\n".join(lines) + "\n"


def _fmt_metric(value: float, stdev: float, repeats: int) -> str:
    text = f"{value:.3f}"
    return text if repeats <= 1 else f"{text} ± {stdev:.3f}"


def _read_key(args: argparse.Namespace) -> str:
    if args.key_file:
        path = Path(args.key_file)
        if not path.exists():
            raise LlmError(f"key file not found: {path}")
        key = path.read_text(encoding="utf-8-sig").strip()
        if not key:
            raise LlmError(f"key file is empty: {path}")
        return key
    for name in ("DEEPSEEK_API_KEY", "OPENAI_API_KEY"):
        value = (os.environ.get(name) or "").strip()
        if value:
            return value
    raise LlmError("no API key: pass --key-file or set DEEPSEEK_API_KEY")


def _resolve_java(path: str | None) -> str:
    if path:
        return path
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.exists():
            return str(candidate)
    found = shutil.which("java")
    if not found:
        raise LlmError("cannot find java; pass --java or set JAVA_HOME")
    return found


def build_parser() -> argparse.ArgumentParser:
    root = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="DocLens real-LLM reranking experiment")
    parser.add_argument("--java", help="path to java executable (default: JAVA_HOME or PATH)")
    parser.add_argument("--jar", type=Path, default=root / "build" / "doclens.jar")
    parser.add_argument("--corpus", type=Path, default=root / "corpus")
    parser.add_argument("--eval", type=Path, default=root / "eval" / "cases.tsv")
    parser.add_argument("--api-base", default=os.environ.get("DOCLENS_API_BASE", "https://api.deepseek.com"))
    parser.add_argument("--model", default=os.environ.get("DOCLENS_MODEL", "deepseek-flash"))
    parser.add_argument("--key-file")
    parser.add_argument("--proxy")
    parser.add_argument("--case-ids", help="comma-separated case ids")
    parser.add_argument("--top-k", type=int, default=10)
    parser.add_argument("--snippet", type=int, default=300)
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--timeout", type=float, default=120.0)
    parser.add_argument("--search-timeout", type=float, default=120.0)
    parser.add_argument("--retries", type=int, default=4)
    parser.add_argument("--temperature", type=float, default=0.0)
    parser.add_argument("--max-tokens", type=int, default=2048)
    parser.add_argument("--workers", type=int, default=6)
    parser.add_argument("--out-dir", type=Path, default=root / "llm" / "results")
    parser.add_argument("--run-id", default=None)
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    try:
        if args.repeats < 1:
            parser.error("--repeats must be >= 1")
        if args.top_k < 1:
            parser.error("--top-k must be >= 1")
        if args.workers < 1:
            parser.error("--workers must be >= 1")
        java = _resolve_java(args.java)
        if not args.jar.exists():
            raise LlmError(f"jar not found: {args.jar}; run ./build.sh first")
        if not args.corpus.is_dir():
            raise LlmError(f"corpus directory not found: {args.corpus}")

        cases = load_eval_cases(args.eval)
        if args.case_ids:
            wanted = {item.strip() for item in args.case_ids.split(",") if item.strip()}
            cases = [case for case in cases if case.id in wanted]
            missing = wanted - {case.id for case in cases}
            if missing:
                raise LlmError("unknown case ids: " + ", ".join(sorted(missing)))
        if not cases:
            raise LlmError("no answerable cases selected")

        api_key = _read_key(args)
        client = OpenAiCompatibleClient(
            base_url=args.api_base,
            api_key=api_key,
            model=args.model,
            timeout=args.timeout,
            retries=args.retries,
            proxy=args.proxy,
            temperature=args.temperature,
            max_tokens=args.max_tokens,
        )

        baselines = collect_baselines(
            cases,
            java=java,
            jar=args.jar,
            corpus=args.corpus,
            k=args.top_k,
            snippet=args.snippet,
            timeout=args.search_timeout,
        )

        created_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        run_id = args.run_id or datetime.now().strftime("%Y%m%d-%H%M%S")
        args.out_dir.mkdir(parents=True, exist_ok=True)
        episodes_path = args.out_dir / f"{run_id}.jsonl"
        summary_path = args.out_dir / f"{run_id}.summary.json"
        markdown_path = args.out_dir / f"{run_id}.summary.md"
        if episodes_path.exists() and episodes_path.stat().st_size > 0:
            raise LlmError(f"output already exists, choose another --run-id: {episodes_path}")

        all_episodes: list[dict[str, Any]] = []
        planned = args.repeats * len(baselines)
        write_lock = threading.Lock()

        def call_one(
            repeat: int, baseline: Mapping[str, Any]
        ) -> tuple[dict[str, Any], dict[str, Any], int, int, int]:
            case: EvalCase = baseline["case"]
            candidates: list[Candidate] = baseline["candidates"]
            prompt_order = shuffle_candidates(case, candidates)
            messages = build_messages(case, prompt_order)
            started = time.perf_counter()
            response = client.complete(messages)
            latency = time.perf_counter() - started
            usage = response.get("usage") or {}
            content = ""
            try:
                content = response["choices"][0]["message"].get("content") or ""
            except (KeyError, IndexError, TypeError) as exc:
                raise LlmError("API response is missing message content") from exc
            raw_ranking = parse_ranking_response(content)
            parse_error = raw_ranking is None
            ranking, missing_ids, unknown_ids = coerce_ranking(
                raw_ranking or [], [candidate.doc_id for candidate in prompt_order]
            )
            metrics = ranking_metrics(ranking, case.relevant)
            episode = {
                "run_id": run_id,
                "model": args.model,
                "case_id": case.id,
                "query": case.query,
                "category": case.category,
                "relevant_doc_id": case.relevant,
                "repeat": repeat,
                "candidate_ids_prompt_order": [
                    candidate.doc_id for candidate in prompt_order
                ],
                "candidate_ids_retrieval_order": [
                    candidate.doc_id for candidate in candidates
                ],
                "candidate_count": baseline["candidate_count"],
                "feature_ranking": baseline["feature_ranking"],
                "hybrid_ranking": baseline["hybrid_ranking"],
                "ranking": ranking,
                "missing_ids": missing_ids,
                "unknown_ids": unknown_ids,
                "parse_error": parse_error,
                "metrics": metrics,
                "feature_metrics": baseline["feature_metrics"],
                "hybrid_metrics": baseline["hybrid_metrics"],
                "usage": usage,
                "latency_seconds": round(latency, 3),
                "messages": messages,
                "response_text": content,
            }
            return episode, metrics, missing_ids, unknown_ids, repeat

        with ThreadPoolExecutor(max_workers=min(args.workers, planned)) as pool:
            futures = [
                pool.submit(call_one, repeat, baseline)
                for repeat in range(1, args.repeats + 1)
                for baseline in baselines
            ]
            done = 0
            for future in as_completed(futures):
                episode, metrics, missing_ids, unknown_ids, repeat = future.result()
                all_episodes.append(episode)
                with write_lock:
                    with episodes_path.open("a", encoding="utf-8") as handle:
                        handle.write(json.dumps(episode, ensure_ascii=False) + "\n")
                done += 1
                print(
                    f"[LLM {repeat}/{args.repeats} {done}/{planned}] "
                    f"{episode['case_id']}: ndcg@10={metrics['ndcg@10']:.3f} "
                    f"missing={missing_ids} unknown={unknown_ids}",
                    file=sys.stderr,
                )

        metadata = {
            "run_id": run_id,
            "runner_version": RUNNER_VERSION,
            "model": args.model,
            "api_base": args.api_base,
            "created_at": created_at,
            "repeats": args.repeats,
            "top_k": args.top_k,
            "snippet": args.snippet,
            "temperature": args.temperature,
            "workers": args.workers,
            "system_prompt": SYSTEM_PROMPT,
        }
        summary = summarise(baselines, all_episodes, metadata)
        summary_path.write_text(
            json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        markdown = summary_markdown(summary)
        markdown_path.write_text(markdown, encoding="utf-8")
        print(markdown)
        print(f"episodes: {episodes_path}", file=sys.stderr)
        print(f"summary:  {summary_path}", file=sys.stderr)
        print(f"markdown: {markdown_path}", file=sys.stderr)
        return 0
    except (LlmError, OSError, ValueError, RuntimeError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
