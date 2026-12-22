package io.github.doclens.eval;

/**
 * 一条文档级检索结果。
 *
 * @param docId 文档 id
 * @param score 得分（不同阶段量纲不同，仅在同一阶段内可比）
 */
public record ScoredDoc(String docId, double score) {
}
