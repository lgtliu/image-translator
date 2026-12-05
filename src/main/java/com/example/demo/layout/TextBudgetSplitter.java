package com.example.demo.layout;

import java.util.ArrayList;
import java.util.List;

/**
 * 译文按权重切分（跨行/跨槽位分配共用）。
 *
 * <p>两种场景共用同一套规则：</p>
 * <ul>
 *   <li>{@link LayoutPlanner#splitTranslation}：整块译文按各行框宽切成行；</li>
 *   <li>渲染阶段把「合并后的语义单元译文」按原始视觉行还原（保持行结构）。</li>
 * </ul>
 *
 * <p>切分优先落在空格与中英文标点上，避免单词被劈成两半；最后一段始终取剩余全文，
 * 保证总字符数守恒。</p>
 */
public final class TextBudgetSplitter {

    /** 单段最少字符数，避免切出「是」这类单字行。 */
    private static final int MIN_CHARS_PER_SEGMENT = 2;

    private TextBudgetSplitter() {
    }

    /**
     * 按权重把文本切成若干段。
     *
     * @param text    待切分文本
     * @param weights 各段权重（非负即可，内部按 ≥1 处理）
     * @return 与 weights 等长的切分结果；入参为空时返回单元素列表
     */
    public static List<String> split(String text, List<Double> weights) {
        String value = text == null ? "" : text.trim();
        if (weights == null || weights.isEmpty()) {
            return List.of(value);
        }
        if (weights.size() == 1) {
            return List.of(value);
        }
        if (value.isEmpty()) {
            List<String> empty = new ArrayList<>(weights.size());
            for (int i = 0; i < weights.size(); i++) {
                empty.add("");
            }
            return empty;
        }
        double total = 0;
        for (Double weight : weights) {
            total += safeWeight(weight);
        }
        int n = weights.size();
        /*
         * 每段至少 2 个字符：按行高切分时窄行只分到「是」这种单字，视觉上像掉字。
         * 文本总长不足 2×段数时退化为“每段 1 字”，避免把字强行吞掉。
         */
        boolean enough = value.length() >= MIN_CHARS_PER_SEGMENT * n;
        int minChars = enough ? MIN_CHARS_PER_SEGMENT : 1;
        List<String> parts = new ArrayList<>(n);
        int cursor = 0;
        for (int i = 0; i < n; i++) {
            int remainingSegments = n - 1 - i;
            int maxEnd = value.length() - remainingSegments * minChars;
            int end = (i == n - 1)
                    ? value.length()
                    : Math.min(maxEnd,
                            cursor + Math.max(minChars,
                                    (int) Math.round(value.length() * safeWeight(weights.get(i)) / total)));
            int cut = end;
            if (end < value.length()) {
                int breakpoint = lastBreak(value, cursor, end);
                if (breakpoint > cursor + minChars - 1) {
                    cut = breakpoint;
                } else {
                    // 找不到标点/空格断点时，禁止把切点落在字母数字串（编号/尺寸/英文词）
                    // 内部：回退到 token 起点，让整个 token 归入后段（详情-24 实测
                    // 「202273」被按权重硬切成两段）。中文不受影响，仅吸附 ASCII 词。
                    cut = snapOutOfToken(value, cursor, end, maxEnd);
                }
            }
            parts.add(value.substring(Math.min(cursor, cut), Math.max(cursor, cut)).trim());
            cursor = Math.max(cursor, cut);
            while (cursor < value.length()
                    && (value.charAt(cursor) == ' ' || value.charAt(cursor) == '\u3000')) {
                cursor++;
            }
        }
        return parts;
    }

    /** 在 {@code [from, to)} 内从后往前找断点（空格或中英文标点），返回切点（含断点字符之前）。 */
    private static int lastBreak(String text, int from, int to) {
        for (int i = to; i > from; i--) {
            char ch = text.charAt(i - 1);
            if (ch == ' ' || ch == '\u3000' || "，。、；：！？,.;:!?".indexOf(ch) >= 0) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 把落在 ASCII 字母数字串内部的切点吸附到词边界。
     *
     * <p>优先回退到 token 起点（整个 token 归入后段，保证值行拿到完整编号）；
     * token 起点已在段首时改为越过 token 结尾（不超过 maxEnd）。</p>
     */
    private static int snapOutOfToken(String text, int from, int cut, int maxEnd) {
        if (cut <= from || cut >= text.length()) {
            return cut;
        }
        if (!isAsciiWord(text.charAt(cut - 1)) || !isAsciiWord(text.charAt(cut))) {
            return cut;
        }
        int start = cut;
        while (start > from && isAsciiWord(text.charAt(start - 1))) {
            start--;
        }
        if (start > from) {
            return start;
        }
        int endOfToken = cut;
        while (endOfToken < maxEnd && endOfToken < text.length()
                && isAsciiWord(text.charAt(endOfToken))) {
            endOfToken++;
        }
        return Math.max(cut, Math.min(maxEnd, endOfToken));
    }

    /** 是否为 ASCII 字母/数字（token 判定只针对拉丁字符与数字，中文任意可切）。 */
    private static boolean isAsciiWord(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9');
    }

    private static double safeWeight(Double weight) {
        return weight == null || weight.isNaN() || weight <= 0 ? 1.0 : weight;
    }

    /**
     * 按阅读顺序拼接两段文本：任一侧含拉丁字母/数字时补空格，纯中文直接相连。
     *
     * @param first  前一段
     * @param second 后一段
     * @return 拼接结果
     */
    public static String join(String first, String second) {
        String a = first == null ? "" : first;
        String b = second == null ? "" : second;
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        return hasLatin(a) || hasLatin(b) ? a + " " + b : a + b;
    }

    /** 文本是否含拉丁字母或数字。 */
    public static boolean hasLatin(String text) {
        if (text == null) {
            return false;
        }
        for (char ch : text.toCharArray()) {
            if ((ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) {
                return true;
            }
        }
        return false;
    }
}
