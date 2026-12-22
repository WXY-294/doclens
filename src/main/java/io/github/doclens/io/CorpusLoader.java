package io.github.doclens.io;

import io.github.doclens.core.Document;
import io.github.doclens.eval.EvalCase;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 语料与评测集的加载器。
 *
 * <p>评测集采用极简的 TSV 格式（制表符分隔），不引入 JSON/YAML 依赖，
 * 这样评测集可以直接在表格工具里编辑。格式为：
 *
 * <pre>
 *   # id | query | relevant_doc_id | category
 *   q001  | 如何配置重排权重 | guide.md | 调参
 * </pre>
 */
public final class CorpusLoader {

    /** 支持的文本扩展名。 */
    private static final List<String> TEXT_EXTENSIONS = List.of(
            ".md", ".txt", ".java", ".py", ".json", ".yaml", ".yml", ".xml", ".html", ".csv", ".properties", ".sh");

    private CorpusLoader() {
    }

    /** 从目录加载全部文本文档。 */
    public static List<Document> loadDocuments(Path root) throws IOException {
        List<Document> docs = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> files = walk
                    .filter(Files::isRegularFile)
                    .filter(CorpusLoader::isTextFile)
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
            for (Path file : files) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (content.isBlank()) {
                    continue;
                }
                Path relative = root.relativize(file);
                String id = relative.toString().replace('\\', '/');
                docs.add(new Document(id, file.toAbsolutePath().toString(), titleOf(relative, content), content));
            }
        }
        return docs;
    }

    /** 从 TSV 文件加载评测用例。相关文档 id 留空表示「语料中无答案」。 */
    public static List<EvalCase> loadEvalCases(Path file) throws IOException {
        List<EvalCase> cases = new ArrayList<>();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (String line : lines) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String[] parts = trimmed.split("\\|", -1);
            if (parts.length < 4) {
                continue;
            }
            String relevant = parts[2].strip();
            List<String> relevantIds = relevant.isEmpty()
                    ? List.of()
                    : List.of(relevant);
            cases.add(new EvalCase(
                    parts[0].strip(),
                    parts[1].strip(),
                    relevantIds,
                    parts[3].strip()));
        }
        return cases;
    }

    /** 文档标题：优先取 Markdown 一级标题，否则用文件名。 */
    private static String titleOf(Path relative, String content) {
        for (String line : content.split("\n", 20)) {
            String stripped = line.strip();
            if (stripped.startsWith("# ")) {
                return stripped.substring(2).strip();
            }
            if (stripped.startsWith("#")) {
                return stripped.replaceAll("^#+\\s*", "").strip();
            }
        }
        Path name = relative.getFileName();
        String fileName = name == null ? relative.toString() : name.toString();
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static boolean isTextFile(Path path) {
        String name = path.getFileName().toString().toLowerCase();
        if (name.startsWith(".") || name.endsWith(".lock")) {
            return false;
        }
        return TEXT_EXTENSIONS.stream().anyMatch(name::endsWith);
    }
}
