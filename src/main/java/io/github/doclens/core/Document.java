package io.github.doclens.core;

import java.util.List;

/**
 * 一篇文档（对应磁盘上的一个文件）。
 *
 * @param id       文档唯一标识
 * @param path     源文件路径
 * @param title    标题（取自文件名或 Markdown 一级标题）
 * @param content  正文全文
 */
public record Document(String id, String path, String title, String content) {

    /** 从内容中提取可展示的摘要片段。 */
    public String snippet(int maxLen) {
        String flat = content.replaceAll("\\s+", " ").trim();
        return flat.length() <= maxLen ? flat : flat.substring(0, maxLen) + "…";
    }

    /** 切分并返回块列表。 */
    public List<Chunk> chunk(Chunker chunker, Chunker.Strategy strategy) {
        return chunker.split(content, strategy).stream()
                .map(text -> new Chunk(id + "#" + title, id, title, path, text))
                .toList();
    }
}
