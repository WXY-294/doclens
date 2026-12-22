package io.github.doclens.test;

import io.github.doclens.core.Bm25Index;
import io.github.doclens.core.Chunk;
import io.github.doclens.core.Chunker;
import io.github.doclens.core.Document;
import io.github.doclens.core.HybridRetriever;
import io.github.doclens.core.Pipeline;
import io.github.doclens.core.Reranker;
import io.github.doclens.core.ScoredChunk;
import io.github.doclens.core.Tokenizer;
import io.github.doclens.core.VectorIndex;
import io.github.doclens.diag.Diagnosis;
import io.github.doclens.eval.EvalCase;
import io.github.doclens.eval.Evaluator;
import io.github.doclens.eval.Metrics;
import io.github.doclens.io.Console;
import io.github.doclens.render.HtmlReport;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 自测套件。
 *
 * <p>刻意<b>不引入 JUnit</b>：项目的核心主张之一是「零第三方依赖、克隆下来就能跑」，
 * 如果测试本身需要先下载依赖，这个主张就被削弱了。这里用最朴素的方式实现断言与
 * 统计，任何 JDK 都能直接运行。
 */
public final class SelfTest {

    private static int passed = 0;
    private static int failed = 0;
    private static final List<String> FAILURES = new ArrayList<>();

    public static void main(String[] args) {
        System.out.println("DocLens 自测");
        System.out.println("=".repeat(70));

        testTokenizer();
        testChunker();
        testBm25();
        testVectorIndex();
        testHybridRetrieval();
        testReranker();
        testMetrics();
        testPipelineEndToEnd();
        testOverConfidence();
        testDocLevelRanking();
        testConsoleWidth();
        testHtmlReport();

        System.out.println("=".repeat(70));
        System.out.printf("通过 %d 项，失败 %d 项%n", passed, failed);
        if (failed > 0) {
            System.out.println();
            FAILURES.forEach(f -> System.out.println("  [FAIL] " + f));
            System.exit(1);
        }
        System.out.println("全部通过");
    }

    // ── 用例 ────────────────────────────────────────────────────────────

    private static void testTokenizer() {
        Tokenizer tokenizer = new Tokenizer();
        List<String> cn = tokenizer.tokenize("检索增强生成");
        check("中文切出单字与 bigram", cn.contains("检") && cn.contains("检索") && cn.size() >= 4);

        List<String> en = tokenizer.tokenize("Hello World, RAG!");
        check("英文按词切分并转小写", en.contains("hello") && en.contains("world") && en.contains("rag"));

        List<String> mixed = tokenizer.tokenize("使用BM25算法进行检索");
        check("中英混排", mixed.contains("bm25") && mixed.contains("检索"));

        check("空输入返回空列表", tokenizer.tokenize("").isEmpty() && tokenizer.tokenize(null).isEmpty());

        Tokenizer withStop = new Tokenizer(true);
        check("停用词被过滤", !withStop.tokenize("the and of").contains("the"));
    }

    private static void testChunker() {
        Chunker chunker = new Chunker(100, 20);
        String text = "第一段内容。\n\n第二段内容。\n\n第三段内容比较长一些，用于测试固定窗口切分的行为是否正确。";

        // 固定窗口：文本短于 chunkSize 时应产出 1 块
        List<String> fixedShort = chunker.split(text, Chunker.Strategy.FIXED);
        check("固定切分：短文本产出 1 块", fixedShort.size() == 1);
        check("固定切分：短文本内容完整", fixedShort.get(0).contains("第三段内容"));

        // 固定窗口：长文本应产出多块，且块长不超过上限
        String longText = "检索增强生成是当前最热门的大模型应用范式之一。".repeat(20);
        List<String> fixed = chunker.split(longText, Chunker.Strategy.FIXED);
        check("固定切分产生多块", fixed.size() >= 2);
        check("固定切分块长不超过上限", fixed.stream().allMatch(c -> c.length() <= 100));
        check("固定切分保留重叠区", fixed.size() >= 2
                && fixed.get(0).length() == 100);

        List<String> recursive = chunker.split(text, Chunker.Strategy.RECURSIVE);
        check("递归切分保留段落", recursive.size() >= 2);

        String md = "# 一级标题\n\n内容甲。\n\n## 二级标题\n\n内容乙。";
        List<String> heading = chunker.split(md, Chunker.Strategy.HEADING);
        check("标题切分带出标题路径",
                heading.stream().anyMatch(c -> c.contains("一级标题")) &&
                        heading.stream().anyMatch(c -> c.contains("二级标题")));

        List<String> sentence = chunker.split("第一句。第二句！第三句？", Chunker.Strategy.SENTENCE);
        check("句子切分按标点断句", sentence.size() == 3);

        check("空文本切分结果为空", chunker.split("   ", Chunker.Strategy.RECURSIVE).isEmpty());

        boolean threw = false;
        try {
            new Chunker(10, 20);
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check("非法 overlap 被拒绝", threw);
    }

    private static void testBm25() {
        Tokenizer tokenizer = new Tokenizer();
        List<Chunk> chunks = List.of(
                new Chunk("a#1", "a", "标题A", "a.md", "检索增强生成是一种把外部知识接入大模型的方法"),
                new Chunk("b#1", "b", "标题B", "b.md", "今天天气不错适合去公园散步喝茶"),
                new Chunk("c#1", "c", "标题C", "c.md", "检索增强生成能显著降低大模型的幻觉问题"));

        Bm25Index index = new Bm25Index(chunks, tokenizer);
        List<ScoredChunk> results = index.search("检索增强生成", tokenizer, 3);
        check("BM25 命中查询词所在块", !results.isEmpty());
        check("BM25 结果含正确文档", results.stream().anyMatch(r -> r.docId().equals("a")));
        check("BM25 对无关文档打分为 0", results.stream().noneMatch(r -> r.docId().equals("b") && r.score() > 0));
        check("BM25 索引词表非空", index.vocabularySize() > 0);
    }

    private static void testVectorIndex() {
        Tokenizer tokenizer = new Tokenizer();
        List<Chunk> chunks = List.of(
                new Chunk("a#1", "a", "标题A", "a.md", "检索增强生成是把外部知识接入大模型的技术"),
                new Chunk("b#1", "b", "标题B", "b.md", "今天天气晴朗适合户外运动"),
                new Chunk("c#1", "c", "标题C", "c.md", "外部知识接入能改善模型的事实性表现"));

        VectorIndex index = new VectorIndex(chunks, tokenizer);
        List<ScoredChunk> results = index.search("外部知识接入", 3);
        check("向量检索返回结果", !results.isEmpty());
        check("向量检索命中语义相近块", results.stream().anyMatch(r -> r.docId().equals("c")));
        check("向量维度为 4096", index.dimension() == 4096);
    }

    private static void testHybridRetrieval() {
        Tokenizer tokenizer = new Tokenizer();
        List<Chunk> chunks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            chunks.add(new Chunk("d" + i + "#1", "d" + i, "文档" + i, "d" + i + ".md",
                    i == 7 ? "重排模型用于在召回后精排候选结果" : "无关的内容片段 number " + i));
        }
        Bm25Index bm25 = new Bm25Index(chunks, tokenizer);
        VectorIndex vector = new VectorIndex(chunks, tokenizer);
        HybridRetriever retriever = new HybridRetriever(bm25, vector, tokenizer);

        List<ScoredChunk> results = retriever.retrieve("重排模型", 5);
        check("混合召回有结果", !results.isEmpty());
        check("混合召回把正确文档排进 Top-3", results.stream().limit(3).anyMatch(r -> r.docId().equals("d7")));

        List<ScoredChunk> dedup = HybridRetriever.dedupByDocument(results);
        check("按文档去重后无重复 docId",
                dedup.stream().map(ScoredChunk::docId).distinct().count() == dedup.size());
    }

    private static void testReranker() {
        Tokenizer tokenizer = new Tokenizer();
        List<Chunk> chunks = List.of(
                new Chunk("exact#1", "exact", "重排配置指南", "e.md", "重排配置指南：调整重排权重可以改变排序结果"),
                new Chunk("partial#1", "partial", "其他文档", "p.md", "重排是一个重要概念，它会涉及很多细节需要讨论和验证"));
        Bm25Index bm25 = new Bm25Index(chunks, tokenizer);
        VectorIndex vector = new VectorIndex(chunks, tokenizer);
        HybridRetriever retriever = new HybridRetriever(bm25, vector, tokenizer);
        Reranker reranker = new Reranker(tokenizer);

        List<ScoredChunk> recalled = retriever.retrieve("重排配置指南", 2);
        List<ScoredChunk> reranked = reranker.rerank("重排配置指南", recalled, 2);
        check("重排结果非空", !reranked.isEmpty());
        check("重排把精确匹配的文档排到第一", reranked.get(0).docId().equals("exact"));
    }

    private static void testMetrics() {
        List<String> ranked = List.of("a", "b", "c", "d");
        Set<String> relevant = Set.of("c");
        check("Recall@1 = 0", Metrics.recallAtK(ranked, relevant, 1) == 0.0);
        check("Recall@3 = 1/1", Metrics.recallAtK(ranked, relevant, 3) == 1.0);
        check("MRR@5 = 1/3", Math.abs(Metrics.mrrAtK(ranked, relevant, 5) - 1.0 / 3) < 1e-9);
        check("NDCG@10 在 (0,1]", Metrics.ndcgAtK(ranked, relevant, 10) > 0
                && Metrics.ndcgAtK(ranked, relevant, 10) <= 1.0);
        check("空相关集指标为 0", Metrics.recallAtK(ranked, Set.of(), 5) == 0.0);
    }

    private static void testPipelineEndToEnd() {
        List<Document> docs = List.of(
                new Document("guide.md", "/tmp/guide.md", "配置指南",
                        "# 配置指南\n\n设置 JAVA_HOME 环境变量指向 JDK 安装目录。\n\n## 重排权重\n\n重排权重决定特征在最终分数中的占比。"),
                new Document("faq.md", "/tmp/faq.md", "常见问题",
                        "# 常见问题\n\n如何提升检索质量？可以通过混合召回与重排优化。"));

        Pipeline pipeline = new Pipeline(docs, Chunker.Strategy.HEADING, 200, 40, true);
        check("流水线产出块", !pipeline.chunks().isEmpty());

        List<ScoredChunk> results = pipeline.search("重排权重", 3);
        check("端到端检索有结果", !results.isEmpty());
        check("端到端命中正确文档", results.stream().anyMatch(r -> r.docId().equals("guide.md")));

        List<EvalCase> cases = List.of(
                new EvalCase("q1", "重排权重", List.of("guide.md"), "调参"),
                new EvalCase("q2", "提升检索质量", List.of("faq.md"), "优化"));
        Evaluator.Report report = Evaluator.evaluate("test", cases,
                pipeline.scorer(Pipeline.Stage.RERANKED), 10);
        check("评测产出指标", report.recallAt5() > 0);
        check("评测用例数正确", report.caseCount() == 2);
    }

    private static void testOverConfidence() {
        // 可答用例：查询命中正确文档，分数高
        // 无答案用例：查询与任何文档都不相关，分数低
        List<EvalCase> cases = List.of(
                new EvalCase("a1", "重排权重", List.of("guide.md"), "调参"),
                new EvalCase("a2", "JAVA_HOME", List.of("guide.md"), "环境"),
                new EvalCase("n1", "区块链智能合约部署流程", List.of(), "无答案型"),
                new EvalCase("n2", "React 微前端接入方式", List.of(), "无答案型"));

        Evaluator.Scorer scorer = (query, topK) -> {
            if (query.contains("重排") || query.contains("JAVA")) {
                return List.of(new io.github.doclens.eval.ScoredDoc("guide.md", 3.0),
                        new io.github.doclens.eval.ScoredDoc("faq.md", 1.0));
            }
            return List.of(new io.github.doclens.eval.ScoredDoc("faq.md", 0.2),
                    new io.github.doclens.eval.ScoredDoc("guide.md", 0.1));
        };

        Evaluator.Report report = Evaluator.evaluate("overconf", cases, scorer, 10);
        check("可答用例与无答案用例分开计数",
                report.answerableCount() == 2 && report.noAnswerCount() == 2);
        check("低分无答案用例不被判为过度自信", report.overConfidentCount() == 0);
        check("过度自信率为 0", report.overConfidenceRate() == 0.0);

        // 构造一个高置信度回答无答案问题的系统
        Evaluator.Scorer overConfidentScorer = (query, topK) ->
                List.of(new io.github.doclens.eval.ScoredDoc("guide.md", 5.0),
                        new io.github.doclens.eval.ScoredDoc("faq.md", 1.0));
        Evaluator.Report report2 = Evaluator.evaluate("overconf", cases, overConfidentScorer, 10);
        check("高置信度回答无答案问题会被判为过度自信", report2.overConfidentCount() == 2);
        check("过度自信率为 100%", report2.overConfidenceRate() == 1.0);
        check("无答案用例不污染召回指标", report2.recallAt5() == 1.0);
    }

    private static void testDocLevelRanking() {
        List<ScoredChunk> chunks = List.of(
                new ScoredChunk(new Chunk("a#1", "a", "A", "a.md", "文本"), 5.0, 0),
                new ScoredChunk(new Chunk("a#2", "a", "A", "a.md", "文本"), 3.0, 1),
                new ScoredChunk(new Chunk("b#1", "b", "B", "b.md", "文本"), 4.0, 2));
        List<io.github.doclens.eval.ScoredDoc> docs =
                Evaluator.docLevelRanking(chunks, 5);
        check("文档级聚合后每篇文档只出现一次", docs.size() == 2);
        check("文档级聚合按最高分排序", docs.get(0).docId().equals("a"));
        check("文档级聚合保留最高分", docs.get(0).score() == 5.0);
    }

    private static void testConsoleWidth() {
        check("ASCII 串宽度等于字符数", Console.displayWidth("abc") == 3);
        check("中文按双列计算", Console.displayWidth("中文") == 4);
        check("中英混排宽度正确", Console.displayWidth("重排RAG") == 4 + 3);
        check("全角标点算双列", Console.displayWidth("（）") == 4);

        String padded = Console.padRight("链路", 10);
        check("右侧补齐到目标显示宽度", Console.displayWidth(padded) == 10);
        check("补齐后以空格结尾", padded.endsWith("  "));

        String cell = Console.cell("混合召回 (RRF)", 24);
        check("单元格对齐到固定列宽", Console.displayWidth(cell) == 24);

        // 超过宽度时按显示宽度截断
        String truncated = Console.truncate("这是一段很长的中文文本内容", 10);
        check("超宽文本被截断且不超宽", Console.displayWidth(truncated) <= 10);
        check("截断后带省略号", truncated.endsWith("…"));

        // 中英文混排的截断不应把汉字劈成半个
        String mixed = Console.truncate("中文abc中文", 7);
        check("混排截断宽度不超标", Console.displayWidth(mixed) <= 7);
    }

    private static void testHtmlReport() {
        Diagnosis.Report diagnosis = Diagnosis.diagnose(
                List.of(new EvalCase("q1", "测试查询", List.of("a.md"), "类别")),
                Map.of("q1", List.of("a.md")),
                Map.of("q1", List.of("a.md")),
                Map.of("q1", List.of("a.md")),
                Map.of("FIXED", 1),
                List.of(new Chunk("a#1", "a", "标题", "a.md", "文本")));

        String html = HtmlReport.render("测试报告", diagnosis, List.of(), List.of("语料：1 篇文档"));
        check("HTML 报告以 DOCTYPE 开头", html.startsWith("<!DOCTYPE html>"));
        check("HTML 报告闭合 body/html", html.contains("</body>") && html.contains("</html>"));
        check("HTML 报告内联样式无外部依赖", !html.contains("<link") && !html.contains("src=\"http"));
        check("HTML 报告包含标题", html.contains("测试报告"));
        check("HTML 报告包含语料信息", html.contains("语料：1 篇文档"));
    }

    // ── 断言框架 ────────────────────────────────────────────────────────
    private static void check(String name, boolean condition) {
        if (condition) {
            passed++;
            System.out.printf("  [PASS] %s%n", name);
        } else {
            failed++;
            FAILURES.add(name);
            System.out.printf("  [FAIL] %s%n", name);
        }
    }
}
