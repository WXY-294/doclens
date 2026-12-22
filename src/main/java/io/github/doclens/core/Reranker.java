package io.github.doclens.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 重排器（Reranker）：在召回之后对候选集做精细化排序。
 *
 * <p><b>为什么要重排</b>：召回阶段追求「快 + 全」，通常用 BM25/向量粗筛上百条；
 * 但它们的排序精度有限，真正送进生成模型的前 K 条往往需要更精细的相关性判断。
 * 工业界的做法是用交叉编码器（Cross-Encoder）逐对打分，但需要神经网络模型依赖。
 *
 * <p>本实现给出一个<b>纯特征、可解释、可离线运行</b>的轻量重排器，
 * 融合 5 个手工特征：
 *
 * <ol>
 *   <li><b>termCoverage</b>：查询词项被覆盖的比例 —— 惩罚只命中部分查询词的块</li>
 *   <li><b>exactPhrase</b>：查询是否原样出现在块中 —— 强信号</li>
 *   <li><b>proximity</b>：查询词项在块中的平均最小跨度 —— 命中位置越聚集越相关</li>
 *   <li><b>titleBoost</b>：查询词出现在标题中的加权 —— 结构化文档的关键信号</li>
 *   <li><b>lengthPenalty</b>：对过长块做惩罚 —— 避免生成阶段被冗余内容淹没</li>
 * </ol>
 *
 * <p>特征全部可单独观察并调权，这正是它相对黑盒模型的工程价值：
 * <b>你能说出每一次排序变化的原因</b>，也能定位是哪一项特征在放大噪声。
 */
public final class Reranker {

    /** 重排权重。 */
    public record Weights(
            double retrievalScore,
            double termCoverage,
            double exactPhrase,
            double proximity,
            double titleBoost,
            double lengthPenalty) {

        public static Weights defaultWeights() {
            // retrievalScore 保留召回阶段的主要信号，特征项只做修正
            return new Weights(2.0, 1.0, 0.8, 0.5, 0.6, 0.3);
        }
    }

    private final Tokenizer tokenizer;
    private final Weights weights;

    public Reranker(Tokenizer tokenizer) {
        this(tokenizer, Weights.defaultWeights());
    }

    public Reranker(Tokenizer tokenizer, Weights weights) {
        this.tokenizer = tokenizer;
        this.weights = weights;
    }

    /**
     * 对候选块重排。
     *
     * @param query    查询串
     * @param candidates 召回候选
     * @param topK     保留数量
     */
    public List<ScoredChunk> rerank(String query, List<ScoredChunk> candidates, int topK) {
        List<String> queryTokens = tokenizer.tokenize(query);
        Set<String> uniqueQueryTokens = new HashSet<>(queryTokens);
        // 用于覆盖率与标题打分的「高信息量词项」：排除单字与过短的英文词
        Set<String> informativeTokens = informativeTokens(uniqueQueryTokens);
        double avgLength = candidates.stream().mapToInt(c -> c.chunk().length()).average().orElse(1.0);

        // 把召回阶段的原始分数归一化到 [0,1]，作为重排的基线信号。
        // 这一步很关键：RRF 融合分与 BM25 对数分、向量夹角分的量纲完全不同，
        // 若不归一化，特征项会直接淹没召回信号，重排反而拉低效果。
        double maxScore = candidates.stream().mapToDouble(ScoredChunk::score).max().orElse(0);
        double minScore = candidates.stream().mapToDouble(ScoredChunk::score).min().orElse(0);
        double scoreRange = maxScore - minScore;

        List<ScoredChunk> scored = new ArrayList<>();
        for (ScoredChunk candidate : candidates) {
            Chunk chunk = candidate.chunk();
            String lowerText = chunk.text().toLowerCase();
            String lowerTitle = chunk.title().toLowerCase();

            // 特征 0：召回分数（归一化后作为基线）
            double normalizedScore = scoreRange == 0
                    ? 1.0
                    : (candidate.score() - minScore) / scoreRange;

            // 特征 1：查询词覆盖率（只用高信息量词项，避免单字噪声）
            List<String> chunkTokens = tokenizer.tokenize(chunk.text());
            Set<String> chunkTokenSet = new HashSet<>(chunkTokens);
            int covered = 0;
            for (String token : informativeTokens) {
                if (chunkTokenSet.contains(token)) {
                    covered++;
                }
            }
            double coverage = informativeTokens.isEmpty() ? 0 : (double) covered / informativeTokens.size();

            // 特征 2：整串精确命中
            double phrase = lowerText.contains(query.toLowerCase()) ? 1.0 : 0.0;

            // 特征 3：词项邻近度（命中位置越集中越好）
            double proximity = computeProximity(queryTokens, chunkTokens);

            // 特征 4：标题命中（同样只用高信息量词项）
            double titleHit = 0;
            for (String token : informativeTokens) {
                if (lowerTitle.contains(token)) {
                    titleHit += 1.0 / Math.max(1, token.length());
                }
            }
            double titleBoost = Math.min(1.0, titleHit);

            // 特征 5：长度惩罚
            double lengthRatio = chunk.length() / Math.max(1.0, avgLength);
            double lengthPenalty = lengthRatio > 1.5 ? (lengthRatio - 1.5) / lengthRatio : 0.0;

            double finalScore = weights.retrievalScore() * normalizedScore
                    + weights.termCoverage() * coverage
                    + weights.exactPhrase() * phrase
                    + weights.proximity() * proximity
                    + weights.titleBoost() * titleBoost
                    - weights.lengthPenalty() * lengthPenalty;

            scored.add(new ScoredChunk(chunk, finalScore, 0));
        }

        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        List<ScoredChunk> out = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, scored.size()); i++) {
            out.add(new ScoredChunk(scored.get(i).chunk(), scored.get(i).score(), i));
        }
        return out;
    }

    /**
     * 挑出具备区分度的查询词项。
     *
     * <p>中文分词会同时产出单字与二字组。单字（如「参」「数」「设」）在几乎所有
     * 块中都会出现，用它们算覆盖率会让所有候选都接近满分，特征失去区分能力；
     * 标题打分同理，「参数」二字出现在标题里的信号远强于「参」「数」分别出现。
     *
     * <p>因此这里只保留：长度 ≥ 2 的中文词项，或长度 ≥ 2 且非停用词的西文词项。
     * 西文侧之所以允许 2 字符，是因为技术标识符（如 {@code k1}、{@code b}）
     * 恰好很短却极具区分度；停用词则由词表过滤。
     *
     * <p>若过滤后为空，则退回使用全部词项，保证特征始终可用。
     */
    private Set<String> informativeTokens(Set<String> allTokens) {
        Set<String> result = new HashSet<>();
        for (String token : allTokens) {
            boolean cjk = !token.isEmpty() && Tokenizer.isCjk(token.charAt(0));
            boolean keep = cjk
                    ? token.length() >= 2
                    : token.length() >= 2 && !Tokenizer.isStopWord(token);
            if (keep) {
                result.add(token);
            }
        }
        return result.isEmpty() ? allTokens : result;
    }

    /**
     * 计算查询词项的平均最小跨度。
     *
     * <p>做法：对每个查询 token，记录它在块中所有出现位置；两两求最小距离；
     * 取所有 token 对的最小距离均值。值越小说明命中越集中，块与查询的主题越贴。
     */
    private double computeProximity(List<String> queryTokens, List<String> chunkTokens) {
        if (queryTokens.size() < 2 || chunkTokens.isEmpty()) {
            return 0.0;
        }
        Map<String, List<Integer>> positions = new HashMap<>();
        for (int i = 0; i < chunkTokens.size(); i++) {
            positions.computeIfAbsent(chunkTokens.get(i), k -> new ArrayList<>()).add(i);
        }

        List<Integer> firstPositions = new ArrayList<>();
        for (String token : queryTokens) {
            List<Integer> pos = positions.get(token);
            if (pos == null || pos.isEmpty()) {
                continue;
            }
            firstPositions.add(pos.get(0));
        }
        if (firstPositions.size() < 2) {
            return 0.0;
        }
        firstPositions.sort(Integer::compareTo);
        int span = firstPositions.get(firstPositions.size() - 1) - firstPositions.get(0);
        // 归一化：跨度 0 视为 1，跨度越大越接近 0
        return 1.0 / (1.0 + span / (double) chunkTokens.size());
    }
}
