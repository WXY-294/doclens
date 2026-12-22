package io.github.doclens.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 混合检索器：把稀疏（BM25）与稠密（向量）两路召回结果用 RRF 融合。
 *
 * <p><b>为什么需要 RRF</b>：BM25 与余弦相似度的分值空间完全不同（一个是概率型对数分，
 * 一个是 [-1,1] 的夹角相似度），直接加权相加需要人工调参且对语料敏感。
 * RRF（Reciprocal Rank Fusion，2022）只依赖<b>名次</b>而非分值，天然免调参：
 *
 * <pre>
 *   RRF(d) = Σ 1 / (k + rank_i(d))        通常 k = 60
 * </pre>
 *
 * <p>这让「稀疏擅长精确术语、稠密擅长语义泛化」的互补性被自动利用，
 * 且不需要为不同召回器做量纲对齐。这也是本项目能在无第三方依赖条件下
 * 实现混合检索的关键。
 */
public final class HybridRetriever {

    private final Bm25Index bm25;
    private final VectorIndex vector;
    private final Tokenizer tokenizer;
    private final int rrfK;
    private final double bm25Weight;
    private final double vectorWeight;

    public HybridRetriever(Bm25Index bm25, VectorIndex vector, Tokenizer tokenizer) {
        this(bm25, vector, tokenizer, 60, 1.0, 1.0);
    }

    public HybridRetriever(Bm25Index bm25, VectorIndex vector, Tokenizer tokenizer,
                           int rrfK, double bm25Weight, double vectorWeight) {
        this.bm25 = bm25;
        this.vector = vector;
        this.tokenizer = tokenizer;
        this.rrfK = rrfK;
        this.bm25Weight = bm25Weight;
        this.vectorWeight = vectorWeight;
    }

    /** 混合召回。返回的分数为 RRF 融合分。 */
    public List<ScoredChunk> retrieve(String query, int topK) {
        int pool = Math.max(topK * 3, 30);
        List<ScoredChunk> sparse = bm25.search(query, tokenizer, pool);
        List<ScoredChunk> dense = vector.search(query, pool);

        Map<String, Double> fused = new HashMap<>();
        Map<String, Chunk> chunkById = new LinkedHashMap<>();

        for (ScoredChunk item : sparse) {
            fused.merge(item.chunk().chunkId(),
                    bm25Weight / (rrfK + item.rank() + 1), Double::sum);
            chunkById.putIfAbsent(item.chunk().chunkId(), item.chunk());
        }
        for (ScoredChunk item : dense) {
            fused.merge(item.chunk().chunkId(),
                    vectorWeight / (rrfK + item.rank() + 1), Double::sum);
            chunkById.putIfAbsent(item.chunk().chunkId(), item.chunk());
        }


        List<Map.Entry<String, Double>> entries = new ArrayList<>(fused.entrySet());
        entries.sort(Map.Entry.<String, Double>comparingByValue().reversed());

        List<ScoredChunk> out = new ArrayList<>();
        int rank = 0;
        for (Map.Entry<String, Double> entry : entries) {
            if (rank >= topK) {
                break;
            }
            out.add(new ScoredChunk(chunkById.get(entry.getKey()), entry.getValue(), rank));
            rank++;
        }
        return out;
    }

    /** 分别返回两路召回结果，供体检模块做逐层归因。 */
    public List<ScoredChunk> retrieveSparse(String query, int topK) {
        return bm25.search(query, tokenizer, topK);
    }

    public List<ScoredChunk> retrieveDense(String query, int topK) {
        return vector.search(query, topK);
    }

    /** 重建一个仅使用稀疏或稠密的检索器，用于消融实验。 */
    public HybridRetriever withWeights(double newBm25Weight, double newVectorWeight) {
        return new HybridRetriever(bm25, vector, tokenizer, rrfK, newBm25Weight, newVectorWeight);
    }

    /** 按 docId 去重，只保留每篇文档的最高分块。 */
    public static List<ScoredChunk> dedupByDocument(List<ScoredChunk> items) {
        Map<String, ScoredChunk> best = new LinkedHashMap<>();
        for (ScoredChunk item : items) {
            best.merge(item.chunk().docId(), item, (a, b) -> a.score() >= b.score() ? a : b);
        }
        List<ScoredChunk> out = new ArrayList<>(best.values());
        out.sort(Comparator.comparingDouble(ScoredChunk::score).reversed());
        List<ScoredChunk> ranked = new ArrayList<>();
        for (int i = 0; i < out.size(); i++) {
            ranked.add(new ScoredChunk(out.get(i).chunk(), out.get(i).score(), i));
        }
        return ranked;
    }
}
