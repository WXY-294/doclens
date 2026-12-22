package io.github.doclens.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 文本切分器：提供 4 种切分策略，用于对比实验与体检归因。
 *
 * <p>切分是 RAG 链路的第一环，也是最容易被忽视的一环。同一批文档，固定长度切分
 * 与按标题结构切分，最终召回率可能相差一倍以上。本类把这几种策略抽象成统一接口，
 * 使它们可以被 {@code ChunkingStrategy} 枚举切换，并在体检报告中做消融对比。
 */
public final class Chunker {

    /** 切分策略。 */
    public enum Strategy {
        /** 固定字符窗口，按步长滑动并保留重叠。 */
        FIXED,
        /** 递归切分：优先按段落，其次按行，再次按句号，最后回落到固定窗口。 */
        RECURSIVE,
        /** 按 Markdown 标题层级切分，标题作为上下文前缀附加到每个块。 */
        HEADING,
        /** 句子级切分，一句一块。 */
        SENTENCE
    }

    private final int chunkSize;
    private final int overlap;

    /** 块大小。 */
    public int chunkSize() {
        return chunkSize;
    }

    /** 重叠字符数。 */
    public int overlap() {
        return overlap;
    }

    public Chunker(int chunkSize, int overlap) {
        if (chunkSize <= 0) {
            throw new IllegalArgumentException("chunkSize must be positive");
        }
        if (overlap < 0 || overlap >= chunkSize) {
            throw new IllegalArgumentException("overlap must be in [0, chunkSize)");
        }
        this.chunkSize = chunkSize;
        this.overlap = overlap;
    }

    /**
     * 按指定策略切分一段文本。
     *
     * @param text     原始文本
     * @param strategy 切分策略
     * @return 切分后的块列表
     */
    public List<String> split(String text, Strategy strategy) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return switch (strategy) {
            case FIXED -> splitFixed(text);
            case RECURSIVE -> splitRecursive(text);
            case HEADING -> splitHeading(text);
            case SENTENCE -> splitSentence(text);
        };
    }

    /** 固定窗口切分，窗口之间保留 {@code overlap} 字符的重叠区。 */
    private List<String> splitFixed(String text) {
        List<String> out = new ArrayList<>();
        int step = chunkSize - overlap;
        for (int start = 0; start < text.length(); start += step) {
            int end = Math.min(start + chunkSize, text.length());
            String piece = text.substring(start, end).trim();
            if (!piece.isEmpty()) {
                out.add(piece);
            }
            if (end == text.length()) {
                break;
            }
        }
        return out;
    }

    /**
     * 递归切分：优先在段落边界断开，段落过长则按行切，仍过长则按句号切，
     * 最后才回落到固定窗口。这种「从粗到细逐级降级」的策略在实践中召回最稳。
     */
    private List<String> splitRecursive(String text) {
        List<String> out = new ArrayList<>();
        for (String paragraph : text.split("\\n\\s*\\n")) {
            String p = paragraph.trim();
            if (p.isEmpty()) {
                continue;
            }
            if (p.length() <= chunkSize) {
                out.add(p);
            } else {
                out.addAll(splitRecursiveUnit(p));
            }
        }
        return out;
    }

    private List<String> splitRecursiveUnit(String unit) {
        List<String> out = new ArrayList<>();
        // 先按行
        StringBuilder buf = new StringBuilder();
        for (String line : unit.split("\\n")) {
            String candidate = buf.length() == 0 ? line : buf + "\n" + line;
            if (candidate.length() > chunkSize && buf.length() > 0) {
                out.add(buf.toString().trim());
                buf = new StringBuilder(line);
            } else {
                buf = new StringBuilder(candidate);
            }
        }
        if (buf.length() > 0 && !buf.toString().isBlank()) {
            out.add(buf.toString().trim());
        }
        // 仍然过长的块按句号再切
        List<String> refined = new ArrayList<>();
        for (String piece : out) {
            if (piece.length() <= chunkSize) {
                refined.add(piece);
            } else {
                refined.addAll(splitBySentence(piece));
            }
        }
        return refined;
    }

    private List<String> splitBySentence(String unit) {
        List<String> out = new ArrayList<>();
        StringBuilder buf = new StringBuilder();
        for (String sentence : unit.split("(?<=[。！？.!?;；])")) {
            if (buf.length() > 0 && buf.length() + sentence.length() > chunkSize) {
                out.add(buf.toString().trim());
                buf = new StringBuilder();
            }
            buf.append(sentence);
        }
        if (!buf.toString().isBlank()) {
            out.add(buf.toString().trim());
        }
        // 兜底：单句都超长时用固定窗口
        List<String> finalOut = new ArrayList<>();
        for (String piece : out) {
            if (piece.length() <= chunkSize) {
                finalOut.add(piece);
            } else {
                finalOut.addAll(splitFixed(piece));
            }
        }
        return finalOut;
    }

    /**
     * 按 Markdown 标题切分。每一块都会带上它所属的标题路径（如 {@code A > B}），
     * 这样即便正文本身没有出现标题词，检索命中时仍能带出结构化上下文 —— 这是
     * 「结构感知切分」相对固定窗口的典型优势。
     */
    private List<String> splitHeading(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String currentHeading = "";
        for (String line : text.split("\n")) {
            if (line.stripLeading().startsWith("#")) {
                if (!current.toString().isBlank()) {
                    out.add(prependHeading(currentHeading, current.toString()));
                    current.setLength(0);
                }
                currentHeading = line.strip().replaceAll("^#+\\s*", "");
            } else {
                current.append(line).append('\n');
            }
        }
        if (!current.toString().isBlank()) {
            out.add(prependHeading(currentHeading, current.toString()));
        }
        return out;
    }

    private String prependHeading(String heading, String body) {
        String h = heading.trim();
        String b = body.trim();
        if (h.isEmpty()) {
            return b;
        }
        return h + "\n" + b;
    }

    /** 按中英文句末标点切句：一句一块，句子过长时回落到固定窗口。 */
    private List<String> splitSentence(String text) {
        List<String> out = new ArrayList<>();
        for (String sentence : text.split("(?<=[。！？.!?])\\s*")) {
            String s = sentence.trim();
            if (s.isEmpty()) {
                continue;
            }
            if (s.length() > chunkSize) {
                out.addAll(splitFixed(s));
            } else {
                out.add(s);
            }
        }
        return out;
    }
}
