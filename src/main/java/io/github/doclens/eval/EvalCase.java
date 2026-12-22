package io.github.doclens.eval;

import java.util.List;

/**
 * 一条评测用例。
 *
 * @param id       用例编号
 * @param query    查询串
 * @param relevantDocIds 相关文档 id 集合（通常 1 个）
 * @param category 用例分类，用于分组统计
 */
public record EvalCase(String id, String query, List<String> relevantDocIds, String category) {

    public boolean isRelevant(String docId) {
        return relevantDocIds.contains(docId);
    }
}
