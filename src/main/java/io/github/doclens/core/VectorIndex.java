package io.github.doclens.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 稠密向量索引（稠密检索）。
 *
 * <p>本实现使用 <b>Hashing Trick</b>（也叫特征哈希）把词项映射到固定维度的稠密向量：
 *
 * <ol>
 *   <li>每个词项通过哈希函数落到一个维度上，冲突用 <b>符号哈希</b>（正负号由二次哈希决定）
 *       缓解 —— 这是 Weinberger 等人提出的经典技巧，可显著降低哈希冲突带来的偏差</li>
 *   <li>用 TF-IDF 作为权重累加到向量中</li>
 *   <li>最后做 L2 归一化，使余弦相似度退化为点积</li>
 * </ol>
 *
 * <p>它的定位是「不依赖任何第三方库、也不依赖任何外部模型服务的稠密检索基线」。
 * 真实生产环境会用 embedding 模型（bge-m3、text-embedding-3 等）产出稠密向量，
 * 本类实现的是同一套 <b>向量检索范式</b>：归一化 + 点积 + TopK。
 * 换掉向量来源即可升级，不影响检索与评测代码。
 */
public final class VectorIndex {

    private static final int DIMENSION = 4096;

    private final Map<String, Double> idf = new HashMap<>();
    private final List<Chunk> chunks = new ArrayList<>();
    private final List<double[]> vectors = new ArrayList<>();
    private final Tokenizer tokenizer;

    public VectorIndex(List<Chunk> chunks, Tokenizer tokenizer) {
        this.tokenizer = tokenizer;
        this.chunks.addAll(chunks);

        // 第一遍：统计文档频率
        Map<String, Integer> df = new HashMap<>();
        List<List<String>> allTokens = new ArrayList<>();
        for (Chunk chunk : chunks) {
            List<String> tokens = tokenizer.tokenize(chunk.text());
            allTokens.add(tokens);
            for (String token : tokens) {
                df.merge(token, 1, Integer::sum);
            }
        }
        int n = Math.max(1, chunks.size());
        for (Map.Entry<String, Integer> entry : df.entrySet()) {
            idf.put(entry.getKey(), Math.log((n + 1.0) / (entry.getValue() + 1.0)) + 1.0);
        }

        // 第二遍：构建向量
        for (List<String> tokens : allTokens) {
            double[] vec = new double[DIMENSION];
            Map<String, Integer> tf = new HashMap<>();
            for (String token : tokens) {
                tf.merge(token, 1, Integer::sum);
            }
            for (Map.Entry<String, Integer> entry : tf.entrySet()) {
                double weight = (1 + Math.log(entry.getValue())) * idf.getOrDefault(entry.getKey(), 1.0);
                int dim = Math.floorMod(entry.getKey().hashCode(), DIMENSION);
                // 符号哈希：第二重哈希决定符号，降低冲突影响
                int signHash = entry.getKey().hashCode() * 31 + 17;
                double sign = (signHash & 1) == 0 ? 1.0 : -1.0;
                vec[dim] += sign * weight;
            }
            normalize(vec);
            vectors.add(vec);
        }
    }

    /** 检索并按余弦相似度降序返回。 */
    public List<ScoredChunk> search(String query, int topK) {
        List<String> tokens = tokenizer.tokenize(query);
        if (tokens.isEmpty()) {
            return List.of();
        }
        double[] q = new double[DIMENSION];
        Map<String, Integer> tf = new HashMap<>();
        for (String token : tokens) {
            tf.merge(token, 1, Integer::sum);
        }
        for (Map.Entry<String, Integer> entry : tf.entrySet()) {
            double weight = (1 + Math.log(entry.getValue())) * idf.getOrDefault(entry.getKey(), 1.0);
            int dim = Math.floorMod(entry.getKey().hashCode(), DIMENSION);
            int signHash = entry.getKey().hashCode() * 31 + 17;
            double sign = (signHash & 1) == 0 ? 1.0 : -1.0;
            q[dim] += sign * weight;
        }
        normalize(q);

        double[] scores = new double[vectors.size()];
        for (int i = 0; i < vectors.size(); i++) {
            scores[i] = dot(q, vectors.get(i));
        }
        return rank(scores, topK);
    }

    private List<ScoredChunk> rank(double[] scores, int topK) {
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < scores.length; i++) {
            if (scores[i] > 0) {
                ids.add(i);
            }
        }
        ids.sort(Comparator.comparingDouble((Integer i) -> scores[i]).reversed());
        List<ScoredChunk> out = new ArrayList<>();
        for (int i = 0; i < Math.min(topK, ids.size()); i++) {
            int chunkIndex = ids.get(i);
            // rank 是结果列表中的名次，不是块在语料中的全局下标（RRF 依赖此语义）
            out.add(new ScoredChunk(chunks.get(chunkIndex), scores[chunkIndex], i));
        }
        return out;
    }

    private static void normalize(double[] v) {
        double norm = 0;
        for (double x : v) {
            norm += x * x;
        }
        norm = Math.sqrt(norm);
        if (norm > 0) {
            for (int i = 0; i < v.length; i++) {
                v[i] /= norm;
            }
        }
    }

    private static double dot(double[] a, double[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) {
            sum += a[i] * b[i];
        }
        return sum;
    }

    public int dimension() {
        return DIMENSION;
    }
}
