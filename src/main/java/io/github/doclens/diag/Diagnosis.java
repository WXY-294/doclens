package io.github.doclens.diag;

import io.github.doclens.core.Chunk;
import io.github.doclens.core.Chunker;
import io.github.doclens.core.ScoredChunk;
import io.github.doclens.eval.EvalCase;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分段归因体检报告。
 *
 * <p>RAG 效果不好时，最常见的困境是「不知道问题出在哪一环」——
 * 是文档解析、切分、召回、重排，还是上下文预算？本类把链路拆成可独立观测的环节，
 * 每一环都给出「观测值 + 判定 + 归因结论」。
 */
public final class Diagnosis {

    /** 单个环节的体检结论。 */
    public record Stage(
            String stage,
            String metric,
            String observed,
            String verdict,
            String conclusion) {
    }

    /** 完整报告。 */
    public record Report(
            List<Stage> stages,
            List<String> bottlenecks,
            List<String> recommendations) {

        public boolean hasBottleneck() {
            return !bottlenecks.isEmpty();
        }
    }

    private Diagnosis() {
    }

    /**
     * 归因分析。
     *
     * @param sparseOnlyRanked 每条用例在「仅稀疏召回」下的文档排名（空表示未命中）
     * @param hybridRanked     每条用例在「混合召回」下的文档排名
     * @param rerankedRanked   每条用例在「混合召回 + 重排」下的文档排名
     * @param chunkCounts      各切分策略下的块数统计
     */
    public static Report diagnose(
            List<EvalCase> cases,
            Map<String, List<String>> sparseOnlyRanked,
            Map<String, List<String>> hybridRanked,
            Map<String, List<String>> rerankedRanked,
            Map<String, Integer> chunkCounts,
            List<Chunk> allChunks) {

        List<Stage> stages = new ArrayList<>();
        List<String> bottlenecks = new ArrayList<>();
        List<String> recommendations = new ArrayList<>();

        // ── 环节 1：切分粒度 ──────────────────────────────────────────────
        double avgLen = allChunks.stream().mapToInt(Chunk::length).average().orElse(0);
        int tinyChunks = (int) allChunks.stream().filter(c -> c.length() < 80).count();
        double tinyRatio = allChunks.isEmpty() ? 0 : (double) tinyChunks / allChunks.size();
        int maxLen = allChunks.stream().mapToInt(Chunk::length).max().orElse(0);

        stages.add(new Stage(
                "① 切分粒度",
                "平均块长 / 过短块占比 / 最长块",
                String.format("%.0f 字符 / %.1f%% / %d 字符", avgLen, tinyRatio * 100, maxLen),
                tinyRatio > 0.25 ? "⚠ 偏碎" : "✅ 合理",
                tinyRatio > 0.25
                        ? "超过 1/4 的块短于 80 字符，语义不完整，容易只命中片段词而丢失主题"
                        : "块长分布正常，切分粒度未发现明显问题"));

        if (tinyRatio > 0.25) {
            bottlenecks.add("切分过碎：短块占比 " + String.format("%.1f%%", tinyRatio * 100));
            recommendations.add("增大 chunkSize（如 500 → 800）或改用 RECURSIVE 策略按语义段落切分，避免碎片化");
        }
        if (maxLen > 1500) {
            bottlenecks.add("存在超长块（" + maxLen + " 字符），会稀释上下文且抬高单次生成成本");
            recommendations.add("对超长块二次切分，或在重排阶段启用长度惩罚（本项目已内置）");
        }

        // ── 环节 2：稀疏召回能力 ──────────────────────────────────────────
        double sparseHit = hitRate(cases, sparseOnlyRanked);
        stages.add(new Stage(
                "② 稀疏召回(BM25)",
                "Top-5 命中率",
                String.format("%.1f%%", sparseHit * 100),
                sparseHit >= 0.7 ? "✅ 良好" : "⚠ 偏弱",
                sparseHit >= 0.7
                        ? "BM25 能稳定找到相关文档，术语匹配能力充足"
                        : "BM25 对该语料的术语匹配不足，可能是查询词与文档用词不一致（口语 vs 术语）"));

        if (sparseHit < 0.7) {
            bottlenecks.add(String.format("BM25 召回偏弱：Top-5 命中率仅 %.1f%%", sparseHit * 100));
            recommendations.add("补齐领域同义词/别名映射，或提高稠密召回权重，让语义泛化补足术语不匹配");
        }

        // ── 环节 3：稠密召回的增益 ────────────────────────────────────────
        double hybridHit = hitRate(cases, hybridRanked);
        double gain = hybridHit - sparseHit;
        stages.add(new Stage(
                "③ 混合召回(RRF)",
                "Top-5 命中率 / 相对稀疏增益",
                String.format("%.1f%% / %+.1f%%", hybridHit * 100, gain * 100),
                gain > 0.02 ? "✅ 融合有效" : (hybridHit >= sparseHit ? "— 无退化" : "⚠ 出现退化"),
                gain > 0.02
                        ? "稠密召回补足了稀疏召回的缺口，RRF 融合策略有效"
                        : "混合召回未带来增益，说明两路召回的误差高度相关（很可能是分词或语料本身的问题）"));

        if (gain > 0.02) {
            recommendations.add(String.format("保持 RRF 融合：混合召回使 Top-5 命中率提升 %.1f 个百分点", gain * 100));
        }

        // ── 环节 4：重排是否真的改善了排序 ────────────────────────────────
        double hybridFirstHit = avgFirstHit(cases, hybridRanked);
        double rerankFirstHit = avgFirstHit(cases, rerankedRanked);
        int improved = 0, degraded = 0;
        for (EvalCase evalCase : cases) {
            int before = firstHit(hybridRanked.get(evalCase.id()), evalCase);
            int after = firstHit(rerankedRanked.get(evalCase.id()), evalCase);
            if (before > 0 && after > 0) {
                if (after < before) {
                    improved++;
                } else if (after > before) {
                    degraded++;
                }
            }
        }
        stages.add(new Stage(
                "④ 重排",
                "平均首位命中位置 / 变好 / 变差",
                String.format("%.2f → %.2f / %d / %d", hybridFirstHit, rerankFirstHit, improved, degraded),
                rerankFirstHit < hybridFirstHit ? "✅ 有效" : "⚠ 无效或退化",
                rerankFirstHit < hybridFirstHit
                        ? "重排把相关文档往前推了，说明特征与相关性方向一致"
                        : "重排没有改善排序，甚至把相关文档推后了 —— 需要检查特征权重是否反向"));

        if (rerankFirstHit >= hybridFirstHit) {
            bottlenecks.add("重排未产生正向收益，排序层可能在放大噪声");
            recommendations.add("检查 titleBoost 与 lengthPenalty 权重；用 eval/ 下的消融脚本逐个关掉特征定位问题项");
        }

        // ── 环节 5：上下文预算 ────────────────────────────────────────────
        double avgTopKChars = 0;
        for (Map.Entry<String, List<String>> entry : hybridRanked.entrySet()) {
            for (String docId : entry.getValue()) {
                // 以文档平均块大小估算送入上下文的字符量
                avgTopKChars += allChunks.stream()
                        .filter(c -> c.docId().equals(docId))
                        .mapToInt(Chunk::length).average().orElse(0);
            }
        }
        int avgHits = cases.isEmpty() ? 1 : (int) Math.round(
                hybridRanked.values().stream().mapToInt(List::size).average().orElse(1));
        avgTopKChars = avgTopKChars / Math.max(1, cases.size() * Math.max(1, avgHits));

        stages.add(new Stage(
                "⑤ 上下文预算",
                "Top-K 送入上下文的估算字符量",
                String.format("≈ %d 字符（K=%d）", (int) avgTopKChars, avgHits),
                avgTopKChars > 6000 ? "⚠ 偏大" : "✅ 合理",
                avgTopKChars > 6000
                        ? "上下文偏大，容易稀释关键信息并抬高成本，建议收紧 K 或压缩块长"
                        : "上下文规模适中，生成阶段的信息密度合理"));

        if (avgTopKChars > 6000) {
            bottlenecks.add("送入上下文的字符量偏大（约 " + (int) avgTopKChars + "），存在信息稀释风险");
            recommendations.add("将 Top-K 收紧到 3~5，或在切分阶段把 chunkSize 从 800 降到 400");
        }

        // ── 切分策略对比 ──────────────────────────────────────────────────
        if (!chunkCounts.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            chunkCounts.forEach((k, v) -> sb.append(k).append('=').append(v).append(' '));
            stages.add(new Stage(
                    "⑥ 切分策略对比",
                    "各策略产出的块数",
                    sb.toString().trim(),
                    "—",
                    "块数越少不等于越好，需结合 Recall@5 一并判断；块数变化剧烈说明策略对内容结构敏感"));
        }

        return new Report(stages, bottlenecks, recommendations);
    }

    private static double hitRate(List<EvalCase> cases, Map<String, List<String>> ranked) {
        if (cases.isEmpty()) {
            return 0;
        }
        int hit = 0;
        for (EvalCase evalCase : cases) {
            if (firstHit(ranked.get(evalCase.id()), evalCase) > 0) {
                hit++;
            }
        }
        return (double) hit / cases.size();
    }

    private static double avgFirstHit(List<EvalCase> cases, Map<String, List<String>> ranked) {
        if (cases.isEmpty()) {
            return 0;
        }
        double sum = 0;
        for (EvalCase evalCase : cases) {
            int pos = firstHit(ranked.get(evalCase.id()), evalCase);
            sum += pos > 0 ? pos : 0;
        }
        return sum / cases.size();
    }

    private static int firstHit(List<String> ranked, EvalCase evalCase) {
        if (ranked == null) {
            return -1;
        }
        for (int i = 0; i < ranked.size(); i++) {
            if (evalCase.isRelevant(ranked.get(i))) {
                return i + 1;
            }
        }
        return -1;
    }

    /** 把报告渲染为纯文本表格，便于 CLI 输出与写入文件。 */
    public static String render(Report report) {
        StringBuilder sb = new StringBuilder();
        sb.append("RAG 链路体检报告\n");
        sb.append("═".repeat(100)).append('\n');
        for (Stage stage : report.stages()) {
            sb.append(String.format("%-16s %-28s %-34s %s%n",
                    stage.stage(), stage.metric(), stage.observed(), stage.verdict()));
            sb.append("                 └─ ").append(stage.conclusion()).append('\n');
        }
        sb.append("═".repeat(100)).append('\n');
        if (report.bottlenecks().isEmpty()) {
            sb.append("未发现明显瓶颈：链路各环节表现均衡。\n");
        } else {
            sb.append("识别到的瓶颈：\n");
            for (int i = 0; i < report.bottlenecks().size(); i++) {
                sb.append("  ").append(i + 1).append(". ").append(report.bottlenecks().get(i)).append('\n');
            }
        }
        sb.append("\n优化建议：\n");
        for (int i = 0; i < report.recommendations().size(); i++) {
            sb.append("  ").append(i + 1).append(". ").append(report.recommendations().get(i)).append('\n');
        }
        return sb.toString();
    }

    /** 供上层使用的便捷构造。 */
    public static Report of(List<Stage> stages, List<String> bottlenecks, List<String> recommendations) {
        return new Report(stages, bottlenecks, recommendations);
    }

    /** 空报告，用于无数据场景。 */
    public static Report empty() {
        return new Report(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    }

    /** 便于外部读取的瓶颈映射。 */
    public static Map<String, String> bottleneckMap(Report report) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < report.bottlenecks().size(); i++) {
            map.put("bottleneck-" + (i + 1), report.bottlenecks().get(i));
        }
        return map;
    }
}
