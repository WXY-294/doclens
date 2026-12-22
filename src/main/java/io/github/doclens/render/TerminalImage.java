package io.github.doclens.render;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * 终端截图渲染器：把一段命令行输出渲染成带窗口装饰的 PNG 图片。
 *
 * <p>用途是给 GitHub README 提供首屏展示图 —— README 里放一张真实的终端输出截图，
 * 比放一堆文字表格更能让人立刻明白「这个工具跑起来长什么样」。
 *
 * <p>实现上刻意只依赖 JDK 的 {@code java.desktop}（AWT + ImageIO），
 * 与项目「零第三方依赖」的主张保持一致。
 *
 * <p><b>中文字体</b>：优先使用 NSimSun（新宋体）。它是等宽 CJK 字体，
 * ASCII 字符恰好占汉字的一半宽度，因此中英混排的终端输出能对齐成列。
 * 若系统没有该字体，则回退到逻辑字体 {@code Monospaced}。
 */
public final class TerminalImage {

    /** 背景色：接近 GitHub 深色主题的终端底色。 */
    private static final Color BG = new Color(0x0D1117);
    /** 标题栏底色。 */
    private static final Color TITLE_BG = new Color(0x161B22);
    /** 默认文字色。 */
    private static final Color FG = new Color(0xE6EDF3);
    /** 命令提示符颜色。 */
    private static final Color PROMPT = new Color(0x7EE787);
    /** 高亮色（用于分隔线、标题）。 */
    private static final Color ACCENT = new Color(0x79C0FF);
    /** 警告色。 */
    private static final Color WARN = new Color(0xFFA657);
    /** 错误色。 */
    private static final Color ERROR = new Color(0xFF7B72);
    /** 注释/次要文字色。 */
    private static final Color MUTED = new Color(0x8B949E);

    private final int fontSize;
    private final String title;

    public TerminalImage(String title) {
        this(title, 16);
    }

    public TerminalImage(String title, int fontSize) {
        this.title = title;
        this.fontSize = fontSize;
    }

    /**
     * 把多行文本渲染为 PNG。
     *
     * @param lines 文本行
     * @param out   输出文件
     */
    public void render(List<String> lines, File out) throws IOException {
        System.setProperty("java.awt.headless", "true");

        Font font = pickFont(fontSize);
        // 用临时画布测量字符尺寸
        BufferedImage probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        Graphics2D pg = probe.createGraphics();
        pg.setFont(font);
        int charWidth = pg.getFontMetrics().charWidth('M');
        int lineHeight = (int) Math.round(pg.getFontMetrics().getHeight() * 1.25);
        int textWidth = 0;
        for (String line : lines) {
            textWidth = Math.max(textWidth, pg.getFontMetrics().stringWidth(line));
        }
        pg.dispose();

        int padding = 24;
        int titleBarHeight = 38;
        int width = textWidth + padding * 2;
        int height = titleBarHeight + lines.size() * lineHeight + padding * 2;

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        g.setColor(BG);
        g.fillRect(0, 0, width, height);

        // 标题栏
        g.setColor(TITLE_BG);
        g.fillRect(0, 0, width, titleBarHeight);
        int dotY = titleBarHeight / 2;
        int dotX = 20;
        Color[] dots = {new Color(0xFF5F56), new Color(0xFFBD2E), new Color(0x27C93F)};
        for (Color dot : dots) {
            g.setColor(dot);
            g.fillOval(dotX, dotY - 6, 12, 12);
            dotX += 20;
        }
        g.setFont(font.deriveFont((float) fontSize - 2));
        g.setColor(MUTED);
        FontMetrics titleMetrics = g.getFontMetrics();
        int titleX = (width - titleMetrics.stringWidth(title)) / 2;
        g.drawString(title, titleX, titleBarHeight / 2 + titleMetrics.getAscent() / 2 - 2);

        // 正文
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        int y = titleBarHeight + padding + fm.getAscent();
        for (String line : lines) {
            drawLine(g, line, padding, y, fm);
            y += lineHeight;
        }

        g.dispose();
        ImageIO.write(image, "png", out);
    }

    /** 按行内容选择颜色，让截图有语义层次而不是一片白字。 */
    private void drawLine(Graphics2D g, String line, int x, int y, FontMetrics fm) {
        String trimmed = line.stripLeading();
        int indent = line.length() - trimmed.length();

        if (trimmed.startsWith("$ ")) {
            g.setColor(PROMPT);
            g.drawString("$ ", x + indent, y);
            g.setColor(FG);
            g.drawString(trimmed.substring(2), x + indent + fm.charWidth('M') * 2, y);
            return;
        }
        if (trimmed.startsWith("===") || trimmed.startsWith("───") || trimmed.startsWith("==")) {
            g.setColor(new Color(0x30363D));
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("⚠") || trimmed.contains("偏弱") || trimmed.contains("偏碎")
                || trimmed.contains("退化") || trimmed.contains("无效")) {
            g.setColor(WARN);
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.contains("✗") || trimmed.contains("失败")) {
            g.setColor(ERROR);
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("✓") || trimmed.contains("✅") || trimmed.contains("有效")
                || trimmed.contains("良好") || trimmed.contains("合理")) {
            g.setColor(PROMPT);
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("#") || trimmed.startsWith("└─") || trimmed.contains("识别到的瓶颈")) {
            g.setColor(MUTED);
            g.drawString(line, x, y);
            return;
        }
        if (trimmed.startsWith("①") || trimmed.startsWith("②") || trimmed.startsWith("③")
                || trimmed.startsWith("④") || trimmed.startsWith("⑤") || trimmed.startsWith("⑥")
                || trimmed.startsWith("链路") || trimmed.startsWith("策略")) {
            g.setColor(ACCENT);
            g.drawString(line, x, y);
            return;
        }
        g.setColor(FG);
        g.drawString(line, x, y);
    }

    /** 读取文本文件并渲染。 */
    public void renderFile(String textFile, File out) throws IOException {
        render(Files.readAllLines(new File(textFile).toPath(), StandardCharsets.UTF_8), out);
    }

    /**
     * 选择可用的等宽字体。
     *
     * <p>依次尝试若干等宽 CJK 字体，取第一个能显示中文的。
     * 用 {@code canDisplayUpTo} 检查中文是否真的有字形，
     * 避免落到「有字体但中文是方框」的退化情况。
     */
    private Font pickFont(int size) {
        String[] candidates = {"NSimSun", "Sarasa Mono SC", "SimSun", "Microsoft YaHei UI"};
        for (String name : candidates) {
            Font font = new Font(name, Font.PLAIN, size);
            if (font.getFamily().equalsIgnoreCase("Dialog") && !name.equalsIgnoreCase("Dialog")) {
                // 字体不存在时 Java 会回退到 Dialog，这里通过 canDisplay 进一步确认
                if (font.canDisplayUpTo("测试中文") != -1) {
                    continue;
                }
            }
            if (font.canDisplayUpTo("测试中文") == -1) {
                return font;
            }
        }
        return new Font(Font.MONOSPACED, Font.PLAIN, size);
    }
}
