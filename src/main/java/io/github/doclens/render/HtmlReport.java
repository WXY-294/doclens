package io.github.doclens.render;

import io.github.doclens.diag.Diagnosis;
import io.github.doclens.eval.Evaluator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * HTML 报告生成器：把体检与评测结果渲染成一份可分享的静态页面。
 *
 * <p>产出的 HTML 是完全自包含的（内联 CSS，无外部资源、无 JavaScript），
 * 因此既可以直接提交到仓库，也可以作为 GitHub Pages 站点发布。
 *
 * <p>设计上刻意保持「零依赖」：不引入任何模板引擎或图表库，
 * 进度条用纯 CSS 实现，页面在无网络环境下也能正常渲染。
 */
public final class HtmlReport {

    private HtmlReport() {
    }

    /**
     * 生成完整的 HTML 报告。
     *
     * @param title      报告标题
     * @param diagnosis  体检报告
     * @param reports    各阶段评测结果
     * @param corpusInfo 语料与配置信息
     */
    public static String render(String title,
                                Diagnosis.Report diagnosis,
                                List<Evaluator.Report> reports,
                                List<String> corpusInfo) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n");
        sb.append("<meta charset=\"UTF-8\">\n");
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n");
        sb.append("<title>").append(escape(title)).append("</title>\n");
        sb.append("<style>\n").append(css()).append("</style>\n");
        sb.append("</head>\n<body>\n");

        // 页头
        sb.append("<header class=\"hero\">\n");
        sb.append("  <div class=\"badge\">DocLens</div>\n");
        sb.append("  <h1>").append(escape(title)).append("</h1>\n");
        sb.append("  <p class=\"subtitle\">本地文档检索与 RAG 质量体检报告</p>\n");
        sb.append("</header>\n");

        sb.append("<main>\n");

        // 配置信息
        if (!corpusInfo.isEmpty()) {
            sb.append("<section class=\"card\">\n  <h2>评测配置</h2>\n  <div class=\"meta-grid\">\n");
            for (String item : corpusInfo) {
                sb.append("    <div class=\"meta-item\">").append(escape(item)).append("</div>\n");
            }
            sb.append("  </div>\n</section>\n");
        }

        // 指标对比
        if (!reports.isEmpty()) {
            // 逐列求最大值，用于高亮每列最优项
            double[] max = new double[6];
            for (int i = 0; i < max.length; i++) {
                max[i] = Double.NEGATIVE_INFINITY;
            }
            for (Evaluator.Report report : reports) {
                double[] values = {
                        report.recallAt1(), report.recallAt3(), report.recallAt5(),
                        report.recallAt10(), report.mrrAt5(), report.ndcgAt10()};
                for (int i = 0; i < values.length; i++) {
                    max[i] = Math.max(max[i], values[i]);
                }
            }

            sb.append("<section class=\"card\">\n  <h2>分阶段指标对比</h2>\n");
            sb.append("  <table>\n    <thead>\n      <tr>");
            sb.append("<th>链路</th><th>R@1</th><th>R@3</th><th>R@5</th><th>R@10</th>");
            sb.append("<th>MRR@5</th><th>NDCG@10</th><th>过度自信率</th></tr>\n    </thead>\n    <tbody>\n");
            for (Evaluator.Report report : reports) {
                sb.append("      <tr>");
                sb.append("<td class=\"label\">").append(escape(report.label())).append("</td>");
                sb.append(cell(report.recallAt1(), max[0]));
                sb.append(cell(report.recallAt3(), max[1]));
                sb.append(cell(report.recallAt5(), max[2]));
                sb.append(cell(report.recallAt10(), max[3]));
                sb.append(cell(report.mrrAt5(), max[4]));
                sb.append(cell(report.ndcgAt10(), max[5]));
                sb.append("<td class=\"num\">").append(pct(report.overConfidenceRate())).append("</td>");
                sb.append("</tr>\n");
            }
            sb.append("    </tbody>\n  </table>\n");
            sb.append("  <p class=\"note\">绿色为该列最优值。R@1 / R@3 / R@5 / R@10 为 Recall@K，"
                    + "衡量相关文档在 Top-K 内的覆盖比例；MRR@5 衡量首个正确结果的排名；"
                    + "NDCG@10 对位置加权，反映排序质量；过度自信率越低说明系统越能识别出「语料中无答案」的问题。</p>\n");
            sb.append("</section>\n");
        }

        // 体检环节
        sb.append("<section class=\"card\">\n  <h2>链路体检</h2>\n  <div class=\"stages\">\n");
        for (Diagnosis.Stage stage : diagnosis.stages()) {
            String verdictClass = verdictClass(stage.verdict());
            sb.append("    <div class=\"stage\">\n");
            sb.append("      <div class=\"stage-head\">\n");
            sb.append("        <span class=\"stage-name\">").append(escape(stage.stage())).append("</span>\n");
            sb.append("        <span class=\"verdict ").append(verdictClass).append("\">")
                    .append(escape(stage.verdict())).append("</span>\n");
            sb.append("      </div>\n");
            sb.append("      <div class=\"stage-metric\">").append(escape(stage.metric())).append("</div>\n");
            sb.append("      <div class=\"stage-value\">").append(escape(stage.observed())).append("</div>\n");
            sb.append("      <div class=\"stage-note\">").append(escape(stage.conclusion())).append("</div>\n");
            sb.append("    </div>\n");
        }
        sb.append("  </div>\n</section>\n");

        // 瓶颈
        if (!diagnosis.bottlenecks().isEmpty()) {
            sb.append("<section class=\"card\">\n  <h2>识别到的瓶颈</h2>\n  <ol class=\"issues\">\n");
            for (String issue : diagnosis.bottlenecks()) {
                sb.append("    <li>").append(escape(issue)).append("</li>\n");
            }
            sb.append("  </ol>\n</section>\n");
        }

        // 建议
        if (!diagnosis.recommendations().isEmpty()) {
            sb.append("<section class=\"card\">\n  <h2>优化建议</h2>\n  <ol class=\"recs\">\n");
            for (String rec : diagnosis.recommendations()) {
                sb.append("    <li>").append(escape(rec)).append("</li>\n");
            }
            sb.append("  </ol>\n</section>\n");
        }

        sb.append("</main>\n");
        sb.append("<footer>\n  <p>由 <strong>DocLens</strong> 生成 · 纯 Java 零依赖实现</p>\n</footer>\n");
        sb.append("</body>\n</html>\n");
        return sb.toString();
    }

    /** 写入文件。 */
    public static void write(Path path, String html) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Files.writeString(path, html, StandardCharsets.UTF_8);
    }

    private static String cell(double value, double highlight) {
        String cls = value >= highlight - 1e-9 ? "num strong" : "num";
        return "<td class=\"" + cls + "\">" + String.format("%.3f", value) + "</td>";
    }

    private static String pct(double value) {
        return String.format("%.1f%%", value * 100);
    }

    private static String verdictClass(String verdict) {
        if (verdict.contains("⚠")) {
            return "warn";
        }
        if (verdict.contains("✅")) {
            return "good";
        }
        return "neutral";
    }

    private static String escape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String css() {
        return """
                :root {
                  --bg: #0d1117;
                  --surface: #161b22;
                  --border: #30363d;
                  --text: #e6edf3;
                  --muted: #8b949e;
                  --accent: #58a6ff;
                  --good: #3fb950;
                  --warn: #d29922;
                  --error: #f85149;
                }
                * { box-sizing: border-box; }
                body {
                  margin: 0;
                  background: var(--bg);
                  color: var(--text);
                  font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang SC",
                               "Hiragino Sans GB", "Microsoft YaHei", sans-serif;
                  line-height: 1.65;
                }
                .hero {
                  padding: 48px 32px 36px;
                  border-bottom: 1px solid var(--border);
                  background: linear-gradient(180deg, #161b22 0%, #0d1117 100%);
                }
                .badge {
                  display: inline-block;
                  padding: 3px 12px;
                  border: 1px solid var(--border);
                  border-radius: 999px;
                  font-size: 13px;
                  color: var(--accent);
                  margin-bottom: 14px;
                }
                .hero h1 { margin: 0 0 8px; font-size: 30px; letter-spacing: .2px; }
                .subtitle { margin: 0; color: var(--muted); font-size: 15px; }
                main { max-width: 1080px; margin: 0 auto; padding: 28px 32px 56px; }
                .card {
                  background: var(--surface);
                  border: 1px solid var(--border);
                  border-radius: 10px;
                  padding: 22px 24px;
                  margin-bottom: 22px;
                }
                .card h2 { margin: 0 0 16px; font-size: 18px; }
                .meta-grid { display: flex; flex-wrap: wrap; gap: 10px; }
                .meta-item {
                  background: #0d1117;
                  border: 1px solid var(--border);
                  border-radius: 6px;
                  padding: 6px 12px;
                  font-size: 13px;
                  color: var(--muted);
                }
                table { width: 100%; border-collapse: collapse; font-size: 14px; }
                th, td { padding: 10px 12px; text-align: right; border-bottom: 1px solid var(--border); }
                th { color: var(--muted); font-weight: 600; font-size: 13px; text-align: right; }
                th:first-child, td:first-child { text-align: left; }
                tbody tr:last-child td { border-bottom: none; }
                td.num { font-variant-numeric: tabular-nums; font-family: ui-monospace, "SF Mono", Menlo, Consolas, monospace; }
                td.strong { color: var(--good); font-weight: 600; }
                td.label { font-weight: 600; }
                .note { margin: 14px 0 0; font-size: 13px; color: var(--muted); }
                .stages { display: grid; gap: 12px; }
                .stage { border: 1px solid var(--border); border-radius: 8px; padding: 14px 16px; background: #0d1117; }
                .stage-head { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
                .stage-name { font-weight: 600; }
                .verdict { font-size: 12px; padding: 2px 10px; border-radius: 999px; border: 1px solid var(--border); }
                .verdict.good { color: var(--good); border-color: rgba(63,185,80,.4); }
                .verdict.warn { color: var(--warn); border-color: rgba(210,153,34,.4); }
                .verdict.neutral { color: var(--muted); }
                .stage-metric { margin-top: 8px; font-size: 12px; color: var(--muted); }
                .stage-value { margin-top: 4px; font-family: ui-monospace, "SF Mono", Menlo, Consolas, monospace; font-size: 14px; }
                .stage-note { margin-top: 8px; font-size: 13px; color: var(--muted); }
                .issues, .recs { margin: 0; padding-left: 22px; }
                .issues li, .recs li { margin-bottom: 8px; }
                .issues li::marker { color: var(--warn); }
                .recs li::marker { color: var(--good); }
                footer { border-top: 1px solid var(--border); padding: 22px 32px; text-align: center; color: var(--muted); font-size: 13px; }
                footer strong { color: var(--accent); }
                @media (max-width: 720px) {
                  main { padding: 20px 16px 40px; }
                  .hero { padding: 34px 18px 26px; }
                  .hero h1 { font-size: 23px; }
                  table { font-size: 12px; }
                  th, td { padding: 8px 6px; }
                }
                """;
    }
}
