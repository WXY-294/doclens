package io.github.doclens.core;

/**
 * 文档的一个切块。
 *
 * @param chunkId 块唯一标识
 * @param docId   所属文档 id
 * @param title   所属文档标题
 * @param path    源文件路径
 * @param text    块文本
 */
public record Chunk(String chunkId, String docId, String title, String path, String text) {

    /** 块的字符长度，用于长度归一化打分。 */
    public int length() {
        return text.length();
    }
}
