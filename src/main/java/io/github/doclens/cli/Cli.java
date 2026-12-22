package io.github.doclens.cli;

import io.github.doclens.core.Chunker;
import io.github.doclens.core.Document;
import io.github.doclens.core.Pipeline;
import io.github.doclens.core.Reranker;
import io.github.doclens.core.ScoredChunk;
import io.github.doclens.diag.Diagnosis;
import io.github.doclens.eval.EvalCase;
import io.github.doclens.eval.Evaluator;
import io.github.doclens.io.CorpusLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 命令行入口。
 *
 * <p>子命令：
 * <ul>
 *   <li>{@code search}  —— 检索文档</li>
 *   <li>{@code eval}   —— 跑评测集，输出 Recall/MRR/NDCG</li>
 *   <li>{@code doctor} —— 分段归因体检，输出瓶颈与优化建议</li>
 *   <li>{@code ablate} —— 切分策略与召回方式消融对比</li>
 * </ul>
 */
public final class Cli {

    private Cli() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length == 0 || args[0].equals("--help") || args[0].equals("-h") || args[0].equals("help")) {
            printHelp();
            return;
        }
        String command = args[0];
        Map<String, String> opts = parseOptions(args, 1);

        try {
            switch (command) {
                case "search" -> cmdSearch(opts);
                case "eval" -> cmdEval(opts);
                case "doctor" -> cmdDoctor(opts);
                case "ablate" -> cmdAblate(opts);
                case "tune" -> cmdTune(opts);
                default -> {
                    System.err.println("未知命令: " + command);
                    printHelp();
                    System.exit(2);
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println("参数错误: " + e.getMessage());
            System.exit(2);
        }
    }

    // ── search ──────────────────────────────────────────────────────────
    private static void cmdSearch(Map<String, String> opts) throws IOException {
        Path corpus = requirePath(opts, "corpus");
        String query = requireValue(opts, "query");
        List<Document> docs = CorpusLoader.loadDocuments(corpus);
        Pipeline pipeline = buildPipeline(docs, opts);

        int topK = Integer.parseInt(opts.getOrDefault("k", "5"));
        List<ScoredChunk> results = pipeline.search(query, topK);

        System.out.println();
        System.out.println("查询: " + query);
        System.out.println("语料: " + docs.size() + " 篇文档 / " + pipeline.chunks().size() + " 个块"
                + " | 策略=" + pipeline.strategy());
        System.out.println("─".repeat(96));
        if (results.isEmpty()) {
            System.out.println("无匹配结果。");
        }
        int idx = 1;
        for (ScoredChunk result : results) {
            System.out.printf("[%d] %-34s  score=%.4f  (%s)%n",
                    idx++, result.chunk().title(), result.score(), result.chunk().path());
            System.out.println("     " + truncate(result.chunk().text(), 120));
            System.out.println();
        }
    }

    // ── eval ────────────────────────────────────────────────────────────
    private static void cmdEval(Map<String, String> opts) throws IOException {
        Path corpus = requirePath(opts, "corpus");
        Path evalFile = requirePath(opts, "eval");
        List<Document> docs = CorpusLoader.loadDocuments(corpus);
        List<EvalCase> cases = CorpusLoader.loadEvalCases(evalFile);
        Pipeline pipeline = buildPipeline(docs, opts);

        System.out.println();
        System.out.println("评测配置");
        System.out.println("─".repeat(96));
        System.out.printf("语料 %d 篇文档 / %d 块 | 策略=%s | chunkSize=%d | 用例 %d 条%n",
                docs.size(), pipeline.chunks().size(), pipeline.strategy(),
                pipeline.chunkSize(), cases.size());

        Map<String, Evaluator.Report> reports = new LinkedHashMap<>();
        reports.put("稀疏召回 (BM25)", Evaluator.evaluate("稀疏召回 (BM25)", cases,
                pipeline.scorer(Pipeline.Stage.SPARSE), 10));
        reports.put("稠密召回 (Vector)", Evaluator.evaluate("稠密召回 (Vector)", cases,
                pipeline.scorer(Pipeline.Stage.DENSE), 10));
        reports.put("混合召回 (RRF)", Evaluator.evaluate("混合召回 (RRF)", cases,
                pipeline.scorer(Pipeline.Stage.HYBRID), 10));
        reports.put("混合+重排", Evaluator.evaluate("混合+重排", cases,
                pipeline.scorer(Pipeline.Stage.RERANKED), 10));

        System.out.println();
        System.out.printf("%-24s %10s %10s %10s %10s %10s %10s %12s%n",
                "链路", "R@1", "R@3", "R@5", "R@10", "MRR@5", "NDCG@10", "过度自信率");
        System.out.println("─".repeat(96));
        for (Evaluator.Report report : reports.values()) {
            System.out.printf("%-24s %10s %10s %10s %10s %10s %10s %12s%n",
                    report.label(),
                    fmt(report.recallAt1()), fmt(report.recallAt3()), fmt(report.recallAt5()),
                    fmt(report.recallAt10()), fmt(report.mrrAt5()), fmt(report.ndcgAt10()),
                    fmt(report.overConfidenceRate()));
        }

        // 分类别召回
        Evaluator.Report best = reports.get("混合+重排");
        System.out.println();
        System.out.printf("可答用例 %d 条 / 无答案用例 %d 条%n",
                best.answerableCount(), best.noAnswerCount());
        System.out.println();
        System.out.println("分类别 Recall@5（混合+重排）");
        System.out.println("─".repeat(96));
        best.recallByCategory().forEach((cat, value) ->
                System.out.printf("  %-24s %s%n", cat, fmt(value)));

        System.out.println();
        System.out.println("过度自信分析（本该拒答的问题上仍高置信度给出结果）");
        System.out.println("─".repeat(96));
        System.out.printf("  无答案用例 %d 条，其中 %d 条被判定为过度自信（%.1f%%）%n",
                best.noAnswerCount(), best.overConfidentCount(), best.overConfidenceRate() * 100);
        System.out.printf("  置信度阈值（可答用例 top-1 分数中位数）= %.3f%n", best.confidenceThreshold());
        for (Evaluator.CaseResult result : best.details()) {
            if (result.evalCase().relevantDocIds().isEmpty()) {
                System.out.printf("    [%s] %-30s top1=%s  首条=%s%n",
                        result.evalCase().id(), truncate(result.evalCase().query(), 28),
                        fmt(result.topScore()),
                        result.rankedDocIds().isEmpty() ? "-" : result.rankedDocIds().get(0));
            }
        }

        // 未命中用例（无答案用例本就应该未命中，它们由过度自信分析单独统计）
        List<Evaluator.CaseResult> misses = best.details().stream()
                .filter(d -> !d.hit() && !d.evalCase().relevantDocIds().isEmpty()).toList();
        if (!misses.isEmpty()) {
            System.out.println();
            System.out.println("未命中用例（Top-10 内未找到相关文档）");
            System.out.println("─".repeat(96));
            for (Evaluator.CaseResult miss : misses) {
                System.out.printf("  [%s] %s  (期望: %s)%n",
                        miss.evalCase().id(), miss.evalCase().query(),
                        String.join(",", miss.evalCase().relevantDocIds()));
            }
        }
        System.out.println();
    }

    // ── doctor ──────────────────────────────────────────────────────────
    private static void cmdDoctor(Map<String, String> opts) throws IOException {
        Path corpus = requirePath(opts, "corpus");
        Path evalFile = requirePath(opts, "eval");
        List<Document> docs = CorpusLoader.loadDocuments(corpus);
        List<EvalCase> cases = CorpusLoader.loadEvalCases(evalFile);
        Pipeline pipeline = buildPipeline(docs, opts);

        Map<String, List<String>> sparse = pipeline.rankByStage(cases, Pipeline.Stage.SPARSE, 10);
        Map<String, List<String>> hybrid = pipeline.rankByStage(cases, Pipeline.Stage.HYBRID, 10);
        Map<String, List<String>> reranked = pipeline.rankByStage(cases, Pipeline.Stage.RERANKED, 10);

        Map<String, Integer> chunkCounts = new LinkedHashMap<>();
        for (Chunker.Strategy strategy : Chunker.Strategy.values()) {
            int count = 0;
            for (Document doc : docs) {
                count += doc.chunk(new Chunker(pipeline.chunkSize(), Math.min(80, pipeline.chunkSize() / 5)),
                        strategy).size();
            }
            chunkCounts.put(strategy.name(), count);
        }

        Diagnosis.Report report = Diagnosis.diagnose(cases, sparse, hybrid, reranked,
                chunkCounts, pipeline.chunks());
        System.out.println();
        System.out.println(Diagnosis.render(report));

        String out = opts.get("out");
        if (out != null && !out.isBlank()) {
            Files.writeString(Paths.get(out), Diagnosis.render(report), StandardCharsets.UTF_8);
            System.out.println("报告已写入: " + out);
        }
    }

    // ── ablate ──────────────────────────────────────────────────────────
    private static void cmdAblate(Map<String, String> opts) throws IOException {
        Path corpus = requirePath(opts, "corpus");
        Path evalFile = requirePath(opts, "eval");
        List<Document> docs = CorpusLoader.loadDocuments(corpus);
        List<EvalCase> cases = CorpusLoader.loadEvalCases(evalFile);

        int chunkSize = Integer.parseInt(opts.getOrDefault("chunk-size", "500"));

        System.out.println();
        System.out.println("切分策略消融（chunkSize=" + chunkSize + "）");
        System.out.println("─".repeat(96));
        System.out.printf("%-14s %8s %10s %10s %10s %10s%n",
                "策略", "块数", "R@3", "R@5", "MRR@5", "NDCG@10");
        System.out.println("─".repeat(96));

        Evaluator.Report best = null;
        Chunker.Strategy bestStrategy = null;
        Evaluator.Report bestRecall = null;
        Chunker.Strategy bestRecallStrategy = null;
        for (Chunker.Strategy strategy : Chunker.Strategy.values()) {
            Pipeline pipeline = new Pipeline(docs, strategy, chunkSize, Math.min(80, chunkSize / 5), true);
            Evaluator.Report report = Evaluator.evaluate(strategy.name(), cases,
                    pipeline.scorer(Pipeline.Stage.RERANKED), 10);
            System.out.printf("%-14s %8d %10s %10s %10s %10s%n",
                    strategy.name(), pipeline.chunks().size(),
                    fmt(report.recallAt3()), fmt(report.recallAt5()),
                    fmt(report.mrrAt5()), fmt(report.ndcgAt10()));
            // 按 NDCG 选「综合最优」：它同时考虑召回与排序位置，比单看 Recall@5 稳健
            if (best == null || report.ndcgAt10() > best.ndcgAt10()) {
                best = report;
                bestStrategy = strategy;
            }
            // 单独记录召回最优者，用于说明「召回好 ≠ 排序好」
            if (bestRecall == null || report.recallAt5() > bestRecall.recallAt5()) {
                bestRecall = report;
                bestRecallStrategy = strategy;
            }
        }
        System.out.println("─".repeat(96));
        if (best != null) {
            System.out.println("综合最优策略 (NDCG@10): " + bestStrategy
                    + "  NDCG=" + fmt(best.ndcgAt10())
                    + "  R@5=" + fmt(best.recallAt5())
                    + "  MRR@5=" + fmt(best.mrrAt5()));
            if (bestRecallStrategy != bestStrategy) {
                System.out.println("注意: 召回最优的是 " + bestRecallStrategy
                        + " (R@5=" + fmt(bestRecall.recallAt5())
                        + ")，但其排序质量更差 (MRR@5=" + fmt(bestRecall.mrrAt5())
                        + " vs " + fmt(best.mrrAt5())
                        + ") —— 召回率高不代表送进上下文的内容就是最相关的。");
            }
        }
        System.out.println();

        // chunkSize 扫描
        System.out.println("chunkSize 扫描（策略=" + bestStrategy + "）");
        System.out.println("─".repeat(96));
        System.out.printf("%-12s %8s %10s %10s %10s%n", "chunkSize", "块数", "R@3", "R@5", "MRR@5");
        System.out.println("─".repeat(96));
        for (int size : new int[]{200, 300, 400, 500, 800, 1000}) {
            Pipeline pipeline = new Pipeline(docs, bestStrategy, size, Math.min(80, size / 5), true);
            Evaluator.Report report = Evaluator.evaluate("size-" + size, cases,
                    pipeline.scorer(Pipeline.Stage.RERANKED), 10);
            System.out.printf("%-12d %8d %10s %10s %10s%n",
                    size, pipeline.chunks().size(),
                    fmt(report.recallAt3()), fmt(report.recallAt5()), fmt(report.mrrAt5()));
        }
        System.out.println();
    }

    // ── tune ────────────────────────────────────────────────────────────
    private static void cmdTune(Map<String, String> opts) throws IOException {
        Path corpus = requirePath(opts, "corpus");
        Path evalFile = requirePath(opts, "eval");
        List<Document> docs = CorpusLoader.loadDocuments(corpus);
        List<EvalCase> cases = CorpusLoader.loadEvalCases(evalFile);

        Chunker.Strategy strategy = Chunker.Strategy.valueOf(
                opts.getOrDefault("strategy", "RECURSIVE").toUpperCase());
        int chunkSize = Integer.parseInt(opts.getOrDefault("chunk-size", "500"));

        // 流水线只构建一次，网格搜索期间复用索引，仅替换重排层
        Pipeline pipeline = new Pipeline(docs, strategy, chunkSize, Math.min(80, chunkSize / 5), true);

        System.out.println();
        System.out.println("重排权重网格搜索（目标指标: " + opts.getOrDefault("metric", "ndcg") + "）");
        System.out.println("─".repeat(96));
        System.out.printf("语料 %d 篇文档 / 用例 %d 条 / 策略=%s / chunkSize=%d%n",
                docs.size(), cases.size(), strategy, chunkSize);
        System.out.println();

        // 候选权重组合
        double[] retrievalWeights = {0.0, 1.0, 2.0, 3.0};
        double[] coverageWeights = {0.0, 0.5, 1.0, 2.0};
        double[] titleWeights = {0.0, 0.3, 0.6, 1.0};
        double[] proximityWeights = {0.0, 0.25, 0.5};

        double bestScore = -1;
        Reranker.Weights bestWeights = null;
        Evaluator.Report bestReport = null;
        int evaluated = 0;

        for (double rw : retrievalWeights) {
            for (double cw : coverageWeights) {
                for (double tw : titleWeights) {
                    for (double pw : proximityWeights) {
                        Reranker.Weights weights = new Reranker.Weights(rw, cw, 0.8, pw, tw, 0.3);
                        Evaluator.Report report = evaluateWithWeights(pipeline, cases, weights);
                        double score = switch (opts.getOrDefault("metric", "ndcg")) {
                            case "recall" -> report.recallAt5();
                            case "mrr" -> report.mrrAt5();
                            default -> report.ndcgAt10();
                        };
                        evaluated++;
                        if (score > bestScore) {
                            bestScore = score;
                            bestWeights = weights;
                            bestReport = report;
                        }
                    }
                }
            }
        }

        System.out.printf("共评估 %d 组权重%n", evaluated);
        System.out.println();
        System.out.println("最优权重组合");
        System.out.println("─".repeat(96));
        System.out.printf("  retrievalScore = %.2f%n", bestWeights.retrievalScore());
        System.out.printf("  termCoverage   = %.2f%n", bestWeights.termCoverage());
        System.out.printf("  exactPhrase    = %.2f%n", bestWeights.exactPhrase());
        System.out.printf("  proximity      = %.2f%n", bestWeights.proximity());
        System.out.printf("  titleBoost     = %.2f%n", bestWeights.titleBoost());
        System.out.printf("  lengthPenalty  = %.2f%n", bestWeights.lengthPenalty());
        System.out.println();
        System.out.printf("该组合下指标: R@1=%.3f R@5=%.3f MRR@5=%.3f NDCG@10=%.3f%n",
                bestReport.recallAt1(), bestReport.recallAt5(),
                bestReport.mrrAt5(), bestReport.ndcgAt10());

        // 与默认权重对比
        Evaluator.Report defaultReport = evaluateWithWeights(pipeline, cases,
                Reranker.Weights.defaultWeights());
        System.out.println();
        System.out.println("与默认权重对比");
        System.out.println("─".repeat(96));
        System.out.printf("  %-22s %10s %10s %10s%n", "配置", "R@5", "MRR@5", "NDCG@10");
        System.out.printf("  %-22s %10s %10s %10s%n", "默认权重",
                fmt(defaultReport.recallAt5()), fmt(defaultReport.mrrAt5()), fmt(defaultReport.ndcgAt10()));
        System.out.printf("  %-22s %10s %10s %10s%n", "最优权重",
                fmt(bestReport.recallAt5()), fmt(bestReport.mrrAt5()), fmt(bestReport.ndcgAt10()));
        System.out.println();
    }

    /** 用给定重排权重构建流水线并评测。 */
    private static Evaluator.Report evaluateWithWeights(Pipeline pipeline, List<EvalCase> cases,
                                                        Reranker.Weights weights) {
        return Evaluator.evaluate("tuned", cases,
                pipeline.withRerankerWeights(weights).scorer(Pipeline.Stage.RERANKED), 10);
    }

    // ── helpers ─────────────────────────────────────────────────────────
    private static Pipeline buildPipeline(List<Document> docs, Map<String, String> opts) {
        Chunker.Strategy strategy = Chunker.Strategy.valueOf(
                opts.getOrDefault("strategy", "RECURSIVE").toUpperCase());
        int chunkSize = Integer.parseInt(opts.getOrDefault("chunk-size", "500"));
        int overlap = Integer.parseInt(opts.getOrDefault("overlap", "80"));
        boolean rerank = !"false".equalsIgnoreCase(opts.getOrDefault("rerank", "true"));
        return new Pipeline(docs, strategy, chunkSize, overlap, rerank);
    }

    private static Map<String, String> parseOptions(String[] args, int from) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = from; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                continue;
            }
            String key = arg.substring(2);
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                opts.put(key, args[++i]);
            } else {
                opts.put(key, "true");
            }
        }
        return opts;
    }

    private static Path requirePath(Map<String, String> opts, String key) {
        String value = requireValue(opts, key);
        Path path = Paths.get(value);
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("路径不存在: " + value);
        }
        return path;
    }

    private static String requireValue(Map<String, String> opts, String key) {
        String value = opts.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少必需参数 --" + key);
        }
        return value;
    }

    private static String fmt(double value) {
        return String.format("%.3f", value);
    }

    private static String truncate(String text, int max) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }

    private static void printHelp() {
        System.out.println("""
                DocLens —— 本地文档检索与 RAG 质量体检工具

                用法:
                  java -jar doclens.jar <命令> [选项]

                命令:
                  search    检索文档
                  eval      在评测集上计算 Recall / MRR / NDCG
                  doctor    分段归因体检，定位链路瓶颈
                  ablate    切分策略与 chunkSize 消融对比
                  tune      重排权重网格搜索

                通用选项:
                  --corpus <dir>      语料目录（必填）
                  --eval <file>       评测集 TSV 文件（eval/doctor/ablate 必填）
                  --strategy <name>   切分策略 FIXED|RECURSIVE|HEADING|SENTENCE（默认 RECURSIVE）
                  --chunk-size <n>    块大小（默认 500）
                  --overlap <n>       重叠字符数（默认 80）
                  --rerank <bool>     是否启用重排（默认 true）

                search 额外选项:
                  --query <text>      查询串（必填）
                  --k <n>             返回条数（默认 5）

                doctor 额外选项:
                  --out <file>        把报告写入文件

                tune 额外选项:
                  --metric <name>     优化目标 ndcg|recall|mrr（默认 ndcg）

                示例:
                  java -jar doclens.jar search --corpus ./corpus --query "如何配置重排权重" --k 5
                  java -jar doclens.jar eval --corpus ./corpus --eval ./eval/cases.tsv
                  java -jar doclens.jar doctor --corpus ./corpus --eval ./eval/cases.tsv --out report.txt
                  java -jar doclens.jar ablate --corpus ./corpus --eval ./eval/cases.tsv
                  java -jar doclens.jar tune --corpus ./corpus --eval ./eval/cases.tsv --metric ndcg
                """);
    }
}
