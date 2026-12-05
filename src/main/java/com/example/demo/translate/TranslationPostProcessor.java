package com.example.demo.translate;

import com.example.demo.service.TranslationGlossary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    private static final Logger log = LoggerFactory.getLogger(TranslationPostProcessor.class);

    /** 非中文目标下，译文中残留的汉字（含连续串）。 */
    private static final Pattern CJK_RESIDUE = Pattern.compile("[\\u4E00-\\u9FFF]+");

    /** 模型爱加的前缀：Translation:/Translated:/译文：/翻译： 等。 */
    private static final Pattern PREFIX = Pattern.compile(
            "^(?i)(?:translation|translated|translate|译文|翻译)\\s*[:：]\\s*");

    /** 标记模型残留的 markdown 代码围栏行。 */
    private static final Pattern FENCE_LINE = Pattern.compile("^```[^\\n]*$");

    /** 术语占比门槛，与 TranslationValidator 保持一致。 */
    private static final double TERM_DOMINANCE = 0.5;

    /**
     * P1-1：窄框/短标签缩写表。只在非中文目标、原文是短标签时启用，
     * 防止 `Remote Control` 被压到 9px 或 `Front View` 被截成 `Frc Vie`。
     */
    private static final String[][] SHORT_LABELS = {
            {"遥控", "REMOTE"}, {"正面", "FRONT"}, {"背面", "BACK"},
            {"侧面", "SIDE"}, {"细节", "DETAIL"}, {"实拍", "SHOT"},
            {"升级版", "UPGRADED"}, {"材质", "MATERIAL"}, {"尺寸", "SIZE"},
            {"适用", "FITS"}, {"功能", "FUNCTION"}
    };

    /** P1-2：竖排/窄框常用短词；源文本短且译文冗长时改用缩写。 */
    private static final String[][] VERTICAL_SHORT_LABELS = {
            {"左侧", "LEFT"}, {"右侧", "RIGHT"}, {"顶部", "TOP"}, {"底部", "BOTTOM"},
            {"内部", "INSIDE"}, {"外部", "OUTSIDE"}, {"展开", "OPEN"}, {"闭合", "CLOSED"},
            {"拼装", "BUILD"}, {"套装", "SET"}, {"系列", "SERIES"}, {"模型", "MODEL"},
            {"说明书", "MANUAL"}, {"颗粒数", "PIECES"}, {"货号", "ITEM NO."},
            {"型号", "MODEL"}, {"品牌", "BRAND"}, {"产地", "ORIGIN"}
    };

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
        // P2-3：中文书名号/方括号统一映射为英文圆括号/引号，避免 {} 与 '' 混排
        text = text.replace('【', '(').replace('】', ')')
                .replace('「', '"').replace('」', '"')
                .replace('『', '"').replace('』', '"');
        text = text.replace("-friend", "-friendly");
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
        if (text.isEmpty() || source == null) {
            return text;
        }
        if (!isChinese(target)) {
            String compact = compactShortLabel(source, text);
            return compact != null ? compact : stripCjkResidue(text);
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

    /**
     * P1-2：渲染端窄框/竖排短词回退入口。
     *
     * @param source      原文
     * @param translation 当前译文
     * @param vertical    是否竖排标签；竖排时允许更激进地采用缩写
     * @return 可替换的短译；无需替换返回 null
     */
    public static String compactForNarrow(String source, String translation, boolean vertical) {
        if (source == null || translation == null) return null;
        String key = source.trim();
        if (key.isEmpty() || key.length() > 8) return null;
        String[][] tables = vertical ? VERTICAL_SHORT_LABELS : SHORT_LABELS;
        for (String[] entry : tables) {
            if (key.equals(entry[0])) {
                String shortText = entry[1];
                int slack = vertical ? 0 : 2;
                if (!shortText.equalsIgnoreCase(translation.trim())
                        && translation.length() > shortText.length() + slack) {
                    log.info("layout:compact-narrow：{} → {}（原文 {}，竖排={}）",
                            translation, shortText, key, vertical);
                    return shortText;
                }
            }
        }
        return null;
    }

    /** 目标语言是否中文；供渲染端跳过非中文目标的短词回退。 */
    public static boolean isChinese(String target) {
        return target != null && target.toLowerCase().startsWith("zh");
    }

    /** 原文是短标签且译文明显冗长时，直接采用缩写表译法。 */
    private static String compactShortLabel(String source, String translation) {
        if (source == null || translation == null || source.length() > 6) {
            return null;
        }
        String key = source.trim();
        for (String[] entry : SHORT_LABELS) {
            if (key.equals(entry[0]) && translation.length() > entry[1].length() + 2) {
                log.info("layout:compact：{} → {}（原文 {}）", translation, entry[1], key);
                return entry[1];
            }
        }
        return null;
    }

    /**
     * P0-4：非中文目标下清除译文里夹带的中文片段。
     *
     * <p>先按型号术语表替换（H轰20 → H-20），再把剩余汉字去掉并折叠空白。
     * 只做清理，不做语义扩写；无法保留任何内容时返回空串，由上层判为空译文。
     */
    private static String stripCjkResidue(String text) {
        if (!CJK_RESIDUE.matcher(text).find()) {
            return text;
        }
        String cleaned = text
                .replace("H轰20", "H-20")
                .replace("轰20", "H-20")
                .replace("运20", "Y-20")
                .replace("歼20", "J-20")
                .replace("直20", "Z-20")
                .replace("联动", " Linked ")
                .replace("一起", " together")
                .replace("一些", " some")
                .replace("一定", " definite");
        cleaned = CJK_RESIDUE.matcher(cleaned).replaceAll("");
        cleaned = cleaned.replaceAll("\\s+", " ").trim();
        // 型号译法后若紧跟英文连字符，补一个空格：H轰20-Strategic → H-20 - Strategic
        cleaned = cleaned.replace("H-20-", "H-20 - ")
                .replace("Y-20-", "Y-20 - ")
                .replace("J-20-", "J-20 - ")
                .replace("Z-20-", "Z-20 - ");
        log.info("cjk-residue：清理非中文译文中的中文片段：{} → {}", text, cleaned);
        return cleaned;
    }
}
