package io.github.doclens.io;

/**
 * 终端文本宽度工具。
 *
 * <p><b>为什么需要它</b>：Java 的 {@code String.format("%-30s", s)} 按<b>字符数</b>补空格，
 * 而中文、日文、韩文的全角字符在等宽终端里占 <b>2 列</b>，半角字符占 1 列。
 * 这意味着含中文的列宽对齐在真实终端里一定是错位的 ——
 * 一个 8 个汉字的字符串在 Java 看来是 8 字符，在终端里却是 16 列。
 *
 * <p>本工具按<b>显示宽度</b>而非字符数计算与补齐，让中英混排的表格能真正对齐。
 * 这不是锦上添花：DocLens 的输出以中文为主，表格错位会直接影响可读性与专业感。
 */
public final class Console {

    private Console() {
    }

    /**
     * 计算字符串在等宽终端里占用的列数。
     *
     * <p>判定规则覆盖 CJK 统一表意文字、假名、谚文、全角标点与全角形式。
     * 这些字符在等宽字体中都是双宽的。
     */
    public static int displayWidth(String text) {
        if (text == null) {
            return 0;
        }
        int width = 0;
        for (int i = 0; i < text.length(); i++) {
            width += isWideChar(text.charAt(i)) ? 2 : 1;
        }
        return width;
    }

    /** 判断是否为双宽字符。 */
    public static boolean isWideChar(char c) {
        return (c >= 0x1100 && c <= 0x115F)   // 韩文字母
                || (c >= 0x2E80 && c <= 0x303E)   // CJK 部首、标点
                || (c >= 0x3041 && c <= 0x33FF)   // 假名、注音、兼容字符
                || (c >= 0x3400 && c <= 0x4DBF)   // CJK 扩展 A
                || (c >= 0x4E00 && c <= 0x9FFF)   // CJK 基本区
                || (c >= 0xA000 && c <= 0xA4CF)   // 彝文
                || (c >= 0xAC00 && c <= 0xD7A3)   // 韩文音节
                || (c >= 0xF900 && c <= 0xFAFF)   // CJK 兼容表意
                || (c >= 0xFE10 && c <= 0xFE19)   // 竖排标点
                || (c >= 0xFE30 && c <= 0xFE6F)   // CJK 兼容形式
                || (c >= 0xFF00 && c <= 0xFF60)   // 全角 ASCII
                || (c >= 0xFFE0 && c <= 0xFFE6)   // 全角符号
                || (c >= 0x20000 && c <= 0x3FFFD); // CJK 扩展 B 及以后
    }

    /**
     * 按显示宽度右侧补空格。
     *
     * @param text  文本
     * @param width 目标列宽
     */
    public static String padRight(String text, int width) {
        if (text == null) {
            text = "";
        }
        int pad = width - displayWidth(text);
        return pad > 0 ? text + " ".repeat(pad) : text;
    }

    /**
     * 按显示宽度截断，超出部分用省略号收尾。
     *
     * @param text     文本
     * @param maxWidth 最大列宽
     */
    public static String truncate(String text, int maxWidth) {
        if (text == null) {
            return "";
        }
        if (displayWidth(text) <= maxWidth) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        int width = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int cw = isWideChar(c) ? 2 : 1;
            if (width + cw > maxWidth - 1) {
                break;
            }
            sb.append(c);
            width += cw;
        }
        return sb + "…";
    }

    /**
     * 按显示宽度截断并右侧补齐到固定列宽，用于表格单元格。
     */
    public static String cell(String text, int width) {
        return padRight(truncate(text, width), width);
    }
}
