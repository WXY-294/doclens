package io.github.doclens.eval;

import io.github.doclens.core.HybridRetriever;
import io.github.doclens.core.ScoredChunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 评测器：在给定检索链路（或链路的一部分）上跑一遍评测集，产出指标。
 *
 * <p>设计要点是 <b>可注入任意召回源</b>：通过 {@link Scorer} 函数接口，
 * 同一个评测器既能评估「稀疏召回 + 重排」的完整链路，也能单独评估
 * 「只有稀疏召回」或「只有哈希向量召回」—— 这正是做消融实验的基础。
 *
 * <p>评测集分为两类用例：
 * <ul>
 *   <li><b>可答用例</b>：标注了相关文档，计算 Recall / MRR / NDCG</li>
 *   <li><b>无答案用例</b>：标注为空，计算<b>过度自信率</b> —— 语料里没有答案，
 *       系统却高置信度地召回了某些文档，这正是 RAG「自信地编造」的温床</li>
 * </ul>
 */
public final class Evaluator {

    /** 召回打分函数：给定查询，返回排序后的文档级结果。 */
    @FunctionalInterface
    public interface Scorer {
        List<ScoredDoc> score(String query, int topK);
    }

    /** 单条用例的评测结果。 */
    public record CaseResult(
            EvalCase evalCase,
            List<String> rankedDocIds,
            int firstHitRank,
            boolean hit,
            double topScore) {
    }

    /** 一组评测的汇总结果。 */
    public record Report(
            String label,
            int caseCount,
            int answerableCount,
            int noAnswerCount,
            int overConfidentCount,
            double confidenceThreshold,
            double recallAt1,
            double recallAt3,
            double recallAt5,
            double recallAt10,
            double mrrAt5,
            double ndcgAt10,
            double overConfidenceRate,
            Map<String, Double> recallByCategory,
            List<CaseResult> details) {

        /** 与另一份报告对比，返回各指标的变化量。 */
        public Report diff(Report baseline) {
            return new Report(label, caseCount, answerableCount, noAnswerCount, overConfidentCount,
                    confidenceThreshold,
                    recallAt1 - baseline.recallAt1,
                    recallAt3 - baseline.recallAt3,
                    recallAt5 - baseline.recallAt5,
                    recallAt10 - baseline.recallAt10,
                    mrrAt5 - baseline.mrrAt5,
                    ndcgAt10 - baseline.ndcgAt10,
                    overConfidenceRate - baseline.overConfidenceRate,
                    recallByCategory, details);
        }
    }

    private Evaluator() {
    }

    /** 对评测集执行一次评测。 */
    public static Report evaluate(String label, List<EvalCase> cases, Scorer scorer, int topK) {
        List<CaseResult> details = new ArrayList<>();
        Map<String, List<Double>> categoryRecall = new LinkedHashMap<>();
        double r1 = 0, r3 = 0, r5 = 0, r10 = 0, mrr = 0, ndcg = 0;

        int answerable = 0;
        int noAnswer = 0;
        int overConfident = 0;
        List<Double> answerableTopScores = new ArrayList<>();

        // 第一轮：跑完全部用例，收集可答用例的 top-1 分数，用于自校准的置信度阈值
        for (EvalCase evalCase : cases) {
            List<ScoredDoc> ranked = scorer.score(evalCase.query(), topK);
            double topScore = ranked.isEmpty() ? 0 : ranked.get(0).score();
            if (!evalCase.relevantDocIds().isEmpty()) {
                answerable++;
                answerableTopScores.add(topScore);
            } else {
                noAnswer++;
            }
        }

        // 置信度阈值取「可答用例 top-1 分数的中位数」：
        // 高于这个水平就认为系统是「有把握地」给出了答案。
        // 用中位数而非硬编码常数，是为了让阈值随语料与模型自适应。
        double confidenceThreshold = median(answerableTopScores);

        // 第二轮：计算指标
        for (EvalCase evalCase : cases) {
            List<ScoredDoc> ranked = scorer.score(evalCase.query(), topK);
            List<String> rankedIds = ranked.stream().map(ScoredDoc::docId).toList();
            double topScore = ranked.isEmpty() ? 0 : ranked.get(0).score();
            Set<String> relevant = new HashSet<>(evalCase.relevantDocIds());

            if (relevant.isEmpty()) {
                // 无答案用例：只看是否过度自信
                if (topScore >= confidenceThreshold) {
                    overConfident++;
                }
                details.add(new CaseResult(evalCase, rankedIds, -1, false, topScore));
                continue;
            }

            int firstHit = -1;
            for (int i = 0; i < rankedIds.size(); i++) {
                if (relevant.contains(rankedIds.get(i))) {
                    firstHit = i + 1;
                    break;
                }
            }
            details.add(new CaseResult(evalCase, rankedIds, firstHit, firstHit > 0, topScore));

            double caseRecall = Metrics.recallAtK(rankedIds, relevant, 5);
            categoryRecall.computeIfAbsent(evalCase.category(), k -> new ArrayList<>()).add(caseRecall);

            r1 += Metrics.recallAtK(rankedIds, relevant, 1);
            r3 += Metrics.recallAtK(rankedIds, relevant, 3);
            r5 += Metrics.recallAtK(rankedIds, relevant, 5);
            r10 += Metrics.recallAtK(rankedIds, relevant, 10);
            mrr += Metrics.mrrAtK(rankedIds, relevant, 5);
            ndcg += Metrics.ndcgAtK(rankedIds, relevant, 10);
        }

        int n = Math.max(1, answerable);
        Map<String, Double> byCategory = new LinkedHashMap<>();
        for (Map.Entry<String, List<Double>> entry : categoryRecall.entrySet()) {
            double sum = 0;
            for (double v : entry.getValue()) {
                sum += v;
            }
            byCategory.put(entry.getKey(), sum / Math.max(1, entry.getValue().size()));
        }

        double overRate = noAnswer == 0 ? 0 : (double) overConfident / noAnswer;

        return new Report(label, cases.size(), answerable, noAnswer, overConfident,
                confidenceThreshold,
                r1 / n, r3 / n, r5 / n, r10 / n, mrr / n, ndcg / n,
                overRate, byCategory, details);
    }

    private static double median(List<Double> values) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        int mid = sorted.size() / 2;
        return sorted.size() % 2 == 1
                ? sorted.get(mid)
                : (sorted.get(mid - 1) + sorted.get(mid)) / 2.0;
    }

    /**
     * 构造一个基于召回器的评测打分函数（不做重排）。
     */
    public static Scorer sparseScorer(HybridRetriever retriever) {
        return (query, topK) -> docLevelRanking(retriever.retrieveSparse(query, topK * 3), topK);
    }

    /**
     * 构造一个基于哈希向量召回的评测打分函数。
     */
    public static Scorer denseScorer(HybridRetriever retriever) {
        return (query, topK) -> docLevelRanking(retriever.retrieveDense(query, topK * 3), topK);
    }

    /**
     * 构造一个混合召回（RRF 融合）的评测打分函数。
     */
    public static Scorer hybridScorer(HybridRetriever retriever) {
        return (query, topK) -> docLevelRanking(retriever.retrieve(query, topK * 3), topK);
    }

    /**
     * 把块级结果转换为文档级排名：同一文档只保留得分最高的块，
     * 再按得分降序排列，最后截断到 {@code topK} 篇文档。
     *
     * <p><b>为什么要先聚合再截断</b>：RAG 系统的实际消费单位是「文档」，
     * 因为送进模型上下文的是若干片段，而片段往往来自同一篇文档。如果按块截断，
     * 一篇文档的多个块会挤占全部 topK 名额，导致文档级的召回被系统性低估。
     * 四个评测阶段必须用同一套聚合口径，否则阶段之间的对比不成立。
     */
    public static List<ScoredDoc> docLevelRanking(List<ScoredChunk> chunks, int topK) {
        Map<String, ScoredChunk> best = new LinkedHashMap<>();
        for (ScoredChunk chunk : chunks) {
            best.merge(chunk.docId(), chunk,
                    (a, b) -> a.score() >= b.score() ? a : b);
        }
        List<ScoredChunk> ordered = new ArrayList<>(best.values());
        ordered.sort(Comparator.comparingDouble(ScoredChunk::score).reversed());
        List<ScoredDoc> ids = new ArrayList<>();
        for (ScoredChunk item : ordered) {
            if (ids.size() >= topK) {
                break;
            }
            ids.add(new ScoredDoc(item.docId(), item.score()));
        }
        return ids;
    }

    /** 把评测用例按类别分组计数，便于报告展示。 */
    public static Map<String, Integer> categoryCounts(List<EvalCase> cases) {
        Map<String, Integer> counts = new HashMap<>();
        for (EvalCase evalCase : cases) {
            counts.merge(evalCase.category(), 1, Integer::sum);
        }
        return counts;
    }
}
