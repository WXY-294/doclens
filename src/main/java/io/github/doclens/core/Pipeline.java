package io.github.doclens.core;

import io.github.doclens.eval.EvalCase;
import io.github.doclens.eval.Evaluator;
import io.github.doclens.eval.ScoredDoc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索链路门面：把切分、建索引、召回、重排串成一条可配置的流水线。
 *
 * <p>这是整个项目的编排中心。所有子系统都通过它暴露，保证「体检报告」
 * 「消融实验」「搜索」三种模式跑的是同一套代码，避免出现「体检用一套逻辑、
 * 实际用另一套逻辑」这种自欺欺人的问题。
 */
public final class Pipeline {

    private final List<Document> documents;
    private final List<Chunk> chunks;
    private final Tokenizer tokenizer;
    private final Bm25Index bm25;
    private final VectorIndex vector;
    private final HybridRetriever retriever;
    private final Reranker rerankerBase;
    private Reranker reranker;
    private final Chunker chunker;
    private final Chunker.Strategy strategy;

    public Pipeline(List<Document> documents, Chunker.Strategy strategy,
                    int chunkSize, int overlap, boolean useRerank) {
        this.documents = List.copyOf(documents);
        this.tokenizer = new Tokenizer();
        this.chunker = new Chunker(chunkSize, overlap);
        this.strategy = strategy;

        List<Chunk> all = new ArrayList<>();
        for (Document doc : documents) {
            all.addAll(doc.chunk(chunker, strategy));
        }
        this.chunks = List.copyOf(all);

        this.bm25 = new Bm25Index(chunks, tokenizer);
        this.vector = new VectorIndex(chunks, tokenizer);
        this.retriever = new HybridRetriever(bm25, vector, tokenizer);
        this.rerankerBase = useRerank ? new Reranker(tokenizer) : null;
        this.reranker = this.rerankerBase;
    }

    /** 检索并重排，返回文档级结果。 */
    public List<ScoredChunk> search(String query, int topK) {
        List<ScoredChunk> recalled = retriever.retrieve(query, Math.max(topK * 3, 30));
        List<ScoredChunk> ranked = reranker != null
                ? reranker.rerank(query, recalled, Math.max(topK * 3, 30))
                : recalled;
        return HybridRetriever.dedupByDocument(ranked).stream()
                .limit(topK)
                .map(s -> new ScoredChunk(s.chunk(), s.score(), s.rank()))
                .toList();
    }

    /** 仅召回不重排，用于消融实验。 */
    public List<ScoredChunk> searchWithoutRerank(String query, int topK) {
        List<ScoredChunk> recalled = retriever.retrieve(query, Math.max(topK * 3, 30));
        return HybridRetriever.dedupByDocument(recalled).stream()
                .limit(topK)
                .map(s -> new ScoredChunk(s.chunk(), s.score(), s.rank()))
                .toList();
    }

    /** 供体检模块使用：构造各阶段的文档排名映射。 */
    public Map<String, List<String>> rankByStage(List<EvalCase> cases, Stage stage, int topK) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (EvalCase evalCase : cases) {
            String query = evalCase.query();
            List<ScoredChunk> items = switch (stage) {
                case SPARSE -> retriever.retrieveSparse(query, topK * 3);
                case DENSE -> retriever.retrieveDense(query, topK * 3);
                case HYBRID -> retriever.retrieve(query, topK * 3);
                case RERANKED -> {
                    List<ScoredChunk> recalled = retriever.retrieve(query, Math.max(topK * 3, 30));
                    yield reranker != null
                            ? reranker.rerank(query, recalled, Math.max(topK * 3, 30))
                            : recalled;
                }
            };
            result.put(evalCase.id(), Evaluator.docLevelRanking(items, topK).stream()
                    .map(ScoredDoc::docId).toList());
        }
        return result;
    }

    /**
     * 就地替换重排权重并返回自身，用于权重网格搜索。
     *
     * <p>之所以做成「就地修改」而不是返回新对象：网格搜索会评估上百组权重，
     * 每组都重建一次倒排索引与向量矩阵会造成大量无谓开销 —— 索引与权重无关，
     * 只有重排层需要重建。
     */
    public Pipeline withRerankerWeights(Reranker.Weights weights) {
        this.reranker = new Reranker(tokenizer, weights);
        return this;
    }

    /** 链路阶段。 */
    public enum Stage {
        SPARSE, DENSE, HYBRID, RERANKED
    }

    public List<Document> documents() {
        return documents;
    }

    public List<Chunk> chunks() {
        return chunks;
    }

    public Tokenizer tokenizer() {
        return tokenizer;
    }

    public Bm25Index bm25() {
        return bm25;
    }

    public VectorIndex vector() {
        return vector;
    }

    public Chunker.Strategy strategy() {
        return strategy;
    }

    public int chunkSize() {
        return chunker.chunkSize();
    }

    /** 构造评测打分函数。 */
    public Evaluator.Scorer scorer(Stage stage) {
        return switch (stage) {
            case SPARSE -> Evaluator.sparseScorer(retriever);
            case DENSE -> Evaluator.denseScorer(retriever);
            case HYBRID -> Evaluator.hybridScorer(retriever);
            case RERANKED -> (query, topK) -> {
                List<ScoredChunk> recalled = retriever.retrieve(query, Math.max(topK * 3, 30));
                List<ScoredChunk> ranked = reranker != null
                        ? reranker.rerank(query, recalled, Math.max(topK * 3, 30))
                        : recalled;
                // 与其他阶段保持一致的文档级聚合口径
                return Evaluator.docLevelRanking(ranked, topK);
            };
        };
    }
}
