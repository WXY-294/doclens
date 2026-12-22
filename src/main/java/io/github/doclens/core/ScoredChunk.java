package io.github.doclens.core;

/**
 * 一条检索结果。
 *
 * @param chunk 命中的块
 * @param score 该路召回器给出的分数（不同召回器分数不可直接比较）
 * @param rank  在该路召回结果中的名次，从 0 开始
 */
public record ScoredChunk(Chunk chunk, double score, int rank) {

    public String docId() {
        return chunk.docId();
    }
}
