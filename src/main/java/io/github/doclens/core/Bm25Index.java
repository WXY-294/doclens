package io.github.doclens.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * BM25 倒排索引（稀疏检索）。
 *
 * <p>BM25 是信息检索领域的经典相关性打分函数，在 RAG 召回阶段长期是强基线。
 * 它的优势是对词频做饱和处理（同一个词出现 10 次不会线性放大得分），
 * 并对文档长度做归一化，避免长文档仅仅因为长而被判定为相关。
 *
 * <p>公式：
 * <pre>
 *   score(D, Q) = Σ IDF(q) * ( f(q,D) * (k1 + 1) )
 *                 / ( f(q,D) + k1 * (1 - b + b * |D| / avgdl) )
 *
 *   IDF(q) = ln( 1 + (N - n(q) + 0.5) / (n(q) + 0.5) )
 * </pre>
 *
 * <p>其中 k1 控制词频饱和速度（默认 1.5），b 控制长度归一化强度（默认 0.75）。
 */
public final class Bm25Index {

    private final Map<String, Map<Integer, Integer>> inverted = new HashMap<>();
    private final Map<Integer, Integer> docLength = new HashMap<>();
    private final List<Chunk> chunks = new ArrayList<>();
    private final double k1;
    private final double b;
    private double avgDocLength;

    public Bm25Index(List<Chunk> chunks, Tokenizer tokenizer) {
        this(chunks, tokenizer, 1.5, 0.75);
    }

    public Bm25Index(List<Chunk> chunks, Tokenizer tokenizer, double k1, double b) {
        this.k1 = k1;
        this.b = b;
        this.chunks.addAll(chunks);

        long totalTokens = 0;
        for (int docId = 0; docId < chunks.size(); docId++) {
            List<String> tokens = tokenizer.tokenize(chunks.get(docId).text());
            docLength.put(docId, tokens.size());
            totalTokens += tokens.size();
            for (String token : tokens) {
                inverted.computeIfAbsent(token, k -> new HashMap<>()).merge(docId, 1, Integer::sum);
            }
        }
        this.avgDocLength = chunks.isEmpty() ? 0.0 : (double) totalTokens / chunks.size();
    }

    /** 检索并返回按 BM25 分数降序排列的结果。 */
    public List<ScoredChunk> search(String query, Tokenizer tokenizer, int topK) {
        List<String> queryTokens = tokenizer.tokenize(query);
        if (queryTokens.isEmpty()) {
            return List.of();
        }
        double[] scores = new double[chunks.size()];
        int n = chunks.size();
        for (String token : queryTokens) {
            Map<Integer, Integer> postings = inverted.get(token);
            if (postings == null) {
                continue;
            }
            int df = postings.size();
            double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
            for (Map.Entry<Integer, Integer> entry : postings.entrySet()) {
                int docId = entry.getKey();
                int tf = entry.getValue();
                int len = docLength.getOrDefault(docId, 0);
                double norm = k1 * (1 - b + b * (avgDocLength == 0 ? 1 : len / avgDocLength));
                scores[docId] += idf * (tf * (k1 + 1)) / (tf + norm);
            }
        }
        return rank(scores, topK);
    }

    /** 把分数数组转换为排序后的结果列表。 */
    List<ScoredChunk> rank(double[] scores, int topK) {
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
            // rank 必须是「在结果列表中的名次」（从 0 开始），而不是块在语料中的全局下标。
            // RRF 融合依赖这个名次计算 1/(k+rank)，混淆两者会让融合完全失效。
            out.add(new ScoredChunk(chunks.get(chunkIndex), scores[chunkIndex], i));
        }
        return out;
    }

    /** 倒排表中包含的词项数量，可用于评估索引稀疏度。 */
    public int vocabularySize() {
        return inverted.size();
    }

    public double avgDocLength() {
        return avgDocLength;
    }

    public int docCount() {
        return chunks.size();
    }
}
