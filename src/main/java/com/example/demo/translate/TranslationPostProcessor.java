package com.example.demo.translate;

import com.example.demo.service.TranslationGlossary;

import java.util.regex.Pattern;

/**
 * 译文结果后处理（模型返回 → 回写图片之前）。
 *
 * <p>大模型即使被要求「只输出 JSON 数组、不要解释」，仍会稳定地犯几类格式错误：
 * 用 {@code **加粗**} 包裹译文、给每条加上 {@code "Translation:"} 前缀、
 * 把整句用引号括起来、在词间插入多余空白。这些字符一旦被画到图片上就是明显的脏数据。</p>
 *
 * <p>本类在 {@code LlmTranslationService.parseArray} 解析出每条译文后统一清理，
 * 并复用 {@link TranslationGlossary} 做术语兜底：当原文基本就是某条固定搭配、
 * 而模型译文没用推荐译法时，直接采用术语表译法。这样即使
 * {@code translation.units=false}（不做回检），术语一致性依然生效。</p>
 *
 * <p>无状态工具类；不改动 TranslationOutcome 等任何现有数据结构。</p>
 */
public final class TranslationPostProcessor {

    /** 模型爱加的前缀：Translation:/Translated:/译文：/翻译： 等。 */
    private static final Pattern PREFIX = Pattern.compile(
            "^(?i)(?:translation|translated|translate|译文|翻译)\\s*[:：]\\s*");

    /** 标记模型残留的 markdown 代码围栏行。 */
    private static final Pattern FENCE_LINE = Pattern.compile("^```[^\\n]*$");

    /** 术语占比门槛，与 TranslationValidator 保持一致。 */
    private static final double TERM_DOMINANCE = 0.5;

    private TranslationPostProcessor() {
    }

    /**
     * 清理单条译文的格式噪声。
     *
     * @param raw 模型返回的原始译文（可为 null）
     * @return 干净译文；输入为 null 时返回空串
     */
    public static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        String text = raw.trim();
        // 1) 代码围栏：```json / ``` 单独成行时剥掉
        if (text.startsWith("```")) {
            String[] lines = text.split("\\R", -1);
            StringBuilder sb = new StringBuilder();
            for (String line : lines) {
                if (FENCE_LINE.matcher(line.trim()).matches()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
            }
            text = sb.toString().trim();
        }
        // 2) 模型自作主张加的说明前缀
        text = PREFIX.matcher(text).replaceFirst("");
        // 3) markdown 强调符（**加粗**、__斜体__、`代码`）
        text = text.replace("**", "").replace("__", "").replace("`", "");
        // 4) 整句被引号包裹时去掉外层引号
        text = stripOuterQuotes(text.trim());
        // 5) 连续空白折叠（保留单个空格；OCR 行文本不含真实换行）
        return text.replaceAll("\\s+", " ").trim();
    }

    /**
     * 清理 + 术语一致性兜底。
     *
     * <p>只在「原文基本就是这条固定搭配」时才强制术语表译法（占比 ≥ 50%），
     * 避免把「Another Boring Gag Gift」这类长句里恰好含术语片段的译文误伤。</p>
     *
     * @param raw    模型返回的原始译文
     * @param source 对应的原文（预处理后的）
     * @param target 目标语言代码
     * @return 可直接回写的译文
     */
    public static String finish(String raw, String source, String target) {
        String text = clean(raw);
        if (text.isEmpty() || source == null || !isChinese(target)) {
            return text;
        }
        String term = TranslationGlossary.match(source);
        if (term == null || term.length() < source.length() * TERM_DOMINANCE) {
            return text;
        }
        String suggestion = TranslationGlossary.suggestion(term);
        if (suggestion == null || suggestion.isBlank()) {
            return text;
        }
        // 模型已经用了推荐译法的主干词：保留模型措辞，不强行替换
        if (containsAnyKeyWord(text, suggestion)) {
            /*
             * 但「主干词 + 少量重复字符」是拆行翻译的典型病（C 类）：WORLD'S 译
             * 「全世界最」后，OKAYEST PERSON 被模型补上「最」译成「最凑合的人」，
             * 上下行连读成「全世界最最凑合的人」。译文只比建议主干多出 ≤2 个字符、
             * 且主干全文都在译文里时，直接采用建议译法消除跨行重复；多出内容较多
             * （模型自行补充说明）时仍保留模型措辞。
             */
            String main = suggestion.replaceAll("（[^）]*）", "").trim();
            if (!main.isEmpty() && text.contains(main)
                    && text.length() > main.length()
                    && text.length() - main.length() <= 2) {
                return suggestion;
            }
            return text;
        }
        // 译文完全没用主干词：模型没遵守术语表，直接采用建议译法
        return suggestion;
    }

    /**
     * 译文是否包含建议译文的任一关键词。
     *
     * <p>与 {@code TranslationValidator.containsAnyKeyWord} 同口径：先去括号补充，
     * 再按标点/空格切词，任一 ≥2 字的词命中即视为遵守术语。</p>
     *
     * @param translation 译文
     * @param suggestion  建议译文
     * @return 命中返回 true
     */
    private static boolean containsAnyKeyWord(String translation, String suggestion) {
        String main = suggestion.replaceAll("（[^）]*）", "").trim();
        if (translation.contains(main)) {
            return true;
        }
        for (String word : main.split("[，,。!！?？\\s]+")) {
            if (word.length() >= 2 && translation.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 去掉成对的外层引号（直引号 / 弯引号 / 书名号式引号）。 */
    private static String stripOuterQuotes(String text) {
        if (text.length() < 2) {
            return text;
        }
        char first = text.charAt(0);
        char last = text.charAt(text.length() - 1);
        boolean paired = (first == '"' && last == '"')
                || (first == '\'' && last == '\'')
                || (first == '\u201C' && last == '\u201D')
                || (first == '\u2018' && last == '\u2019');
        return paired ? text.substring(1, text.length() - 1).trim() : text;
    }

    /** 目标语言是否为中文（与项目内其他判定口径一致）。 */
    private static boolean isChinese(String target) {
        return target != null && target.toLowerCase().startsWith("zh");
    }
}
