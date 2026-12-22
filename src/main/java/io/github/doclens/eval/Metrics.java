package io.github.doclens.eval;

import java.util.List;
import java.util.Set;

/**
 * 检索评测指标。
 *
 * <p>只依赖 JDK 提供的 {@link Math}，无第三方依赖。
 */
public final class Metrics {

    /** log2 的常数近似，避免依赖 Math.log2 的浮点边界行为。 */
    private static final double LOG2 = Math.log(2.0);

    private Metrics() {
    }

    /**
     * Recall@K：前 K 条结果覆盖了多大比例的相关文档。
     *
     * <p>这是 RAG 场景最关键的指标 —— 因为 RAG 是「检索 Top-K 塞进上下文」，
     * 正确答案只有被检索到才可能被生成。Recall@1 低说明链路不行，
     * 但 Recall@K（K=5/10）更能反映「有没有救回来的机会」。
     */
    public static double recallAtK(List<String> rankedDocIds, Set<String> relevant, int k) {
        if (relevant.isEmpty()) {
            return 0.0;
        }
        int hit = 0;
        for (int i = 0; i < Math.min(k, rankedDocIds.size()); i++) {
            if (relevant.contains(rankedDocIds.get(i))) {
                hit++;
            }
        }
        return (double) hit / relevant.size();
    }

    /**
     * MRR@K：首个正确结果排名的倒数均值。
     *
     * <p>衡量「正确答案排得够靠前吗」。RAG 通常只取 Top-3~5 进上下文，
     * 所以 MRR@5 比 MRR@10 更有参考价值。
     */
    public static double mrrAtK(List<String> rankedDocIds, Set<String> relevant, int k) {
        for (int i = 0; i < Math.min(k, rankedDocIds.size()); i++) {
            if (relevant.contains(rankedDocIds.get(i))) {
                return 1.0 / (i + 1);
            }
        }
        return 0.0;
    }

    /**
     * NDCG@K：折损累积收益，位置越靠前的正确结果权重越高。
     *
     * <p>相比 MRR，NDCG 能区分「Top1 对」和「Top1 对但 Top2 也对」的差异，
     * 更适合评估重排阶段的改进幅度。
     */
    public static double ndcgAtK(List<String> rankedDocIds, Set<String> relevant, int k) {
        if (relevant.isEmpty()) {
            return 0.0;
        }
        double dcg = 0;
        for (int i = 0; i < Math.min(k, rankedDocIds.size()); i++) {
            if (relevant.contains(rankedDocIds.get(i))) {
                dcg += 1.0 / (LOG2 * Math.log(i + 2.0));
            }
        }
        double idcg = 0;
        for (int i = 0; i < Math.min(k, relevant.size()); i++) {
            idcg += 1.0 / (LOG2 * Math.log(i + 2.0));
        }
        return idcg == 0 ? 0 : dcg / idcg;
    }

    /** 格式化百分比。 */
    public static String pct(double value) {
        return String.format("%.1f%%", value * 100);
    }
}
