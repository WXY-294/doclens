package io.github.doclens.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 轻量分词器：英文按词切分，中文按「单字 + 相邻二元组」切分。
 *
 * <p>这是一个面向教学与工程演示的 <b>无词典</b> 分词器。真实工业场景里中文分词通常
 * 依赖词典或统计模型（如 jieba、HanLP、HanLP 的 CRF 分词），但那会引入第三方依赖。
 * 本项目的目标是把检索链路完整跑通并可解释，因此采用「字符 bigram」这一经典方案：
 *
 * <ul>
 *   <li>英文/数字：按非字母数字边界切分，转小写</li>
 *   <li>中文/日文汉字：同时产出单字 token 与相邻二字组 token</li>
 *   <li>其余字符（如标点）作为分隔符丢弃</li>
 * </ul>
 *
 * <p>bigram 方案无需词典即可获得可用的中文召回质量，这是它相对单字方案的主要优势：
 * 单字方案在「检索」「向量」这类词上噪声极大，而 bigram 能保留词级语义。
 */
public final class Tokenizer {

    /** 极简停用词表：这些词在英文技术文档中几乎不携带区分度。 */
    private static final Set<String> STOP_WORDS = new HashSet<>(Arrays.asList(
            "a", "an", "the", "is", "are", "was", "were", "be", "been", "being",
            "to", "of", "in", "on", "at", "by", "for", "with", "and", "or", "but",
            "if", "then", "else", "when", "while", "do", "does", "did", "so",
            "it", "its", "this", "that", "these", "those", "as", "from", "we",
            "you", "they", "he", "she", "i", "not", "no", "can", "will", "would",
            "should", "could", "have", "has", "had", "there", "here", "which",
            "what", "who", "how", "than", "too", "very", "just", "also"));

    private final boolean removeStopWords;

    public Tokenizer() {
        this(false);
    }

    public Tokenizer(boolean removeStopWords) {
        this.removeStopWords = removeStopWords;
    }

    /**
     * 把文本切分为 token 序列。
     *
     * @param text 原始文本，可为 {@code null}
     * @return token 列表，永不为 {@code null}
     */
    public List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return tokens;
        }
        String lower = text.toLowerCase();
        StringBuilder latin = new StringBuilder();
        // 记录上一个汉字，用于生成 bigram
        char prevCjk = 0;

        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);

            if (isCjk(c)) {
                flushLatin(latin, tokens);
                // 单字 token
                tokens.add(String.valueOf(c));
                // 与上一个汉字组成 bigram
                if (prevCjk != 0) {
                    tokens.add("" + prevCjk + c);
                }
                prevCjk = c;
            } else if (Character.isLetterOrDigit(c)) {
                latin.append(c);
                prevCjk = 0;
            } else {
                // 标点/空白等：切断 latin 词与 bigram 链
                flushLatin(latin, tokens);
                prevCjk = 0;
            }
        }
        flushLatin(latin, tokens);
        return tokens;
    }

    private void flushLatin(StringBuilder latin, List<String> tokens) {
        if (latin.length() == 0) {
            return;
        }
        String word = latin.toString();
        latin.setLength(0);
        if (removeStopWords && STOP_WORDS.contains(word)) {
            return;
        }
        if (word.length() == 1 && removeStopWords && !Character.isDigit(word.charAt(0))) {
            return;
        }
        tokens.add(word);
    }

    /** 判断是否为 CJK 统一表意文字（含扩展 A 与兼容区）。 */
    public static boolean isCjk(char c) {
        return (c >= 0x4E00 && c <= 0x9FFF)
                || (c >= 0x3400 && c <= 0x4DBF)
                || (c >= 0xF900 && c <= 0xFAFF);
    }

    /** 判断词项是否为停用词。 */
    public static boolean isStopWord(String token) {
        return STOP_WORDS.contains(token);
    }
}
