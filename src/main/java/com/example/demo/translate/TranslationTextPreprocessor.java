package com.example.demo.translate;

/**
 * OCR 原文预处理（送入翻译模型前的无损归一化）。
 *
 * <p>图片文字经 OCR 识别后常带有「模型不该看到」的噪声：全角英文字母
 * （{@code Ｗｅｌｃｏｍｅ}）、弯引号（{@code WORLD’S}）、零宽字符、
 * 识别框拼接产生的多余空白。这些字符会显著降低提示词的可预测性——
 * 模型要么把全角字母当成特殊符号原样吐回，要么把弯引号当成排版符号改写整句。</p>
 *
 * <p>本类只做<b>不改变语义</b>的清洗：全角 ASCII 转半角、撇号统一、
 * 零宽/控制字符剔除、连续空白折叠。不做纠错、不做删词，避免把原文信息改丢。</p>
 *
 * <p>无状态工具类，所有方法均为静态方法，不改变任何现有接口或数据结构。</p>
 */
public final class TranslationTextPreprocessor {

    /** 全角 ASCII  printable 区间起点（U+FF01 ! ～ U+FF5E ~）。 */
    private static final char FULLWIDTH_START = 0xFF01;
    /** 全角 ASCII  printable 区间终点。 */
    private static final char FULLWIDTH_END = 0xFF5E;
    /** 全角与半角 ASCII 的码位差。 */
    private static final char FULLWIDTH_OFFSET = 0xFEE0;
    /** 表意空格 U+3000。 */
    private static final char IDEOGRAPHIC_SPACE = 0x3000;

    private TranslationTextPreprocessor() {
    }

    /**
     * 归一化单行 OCR 文本。
     *
     * <ol>
     *   <li>全角 ASCII（含全角标点）转半角；表意空格转普通空格；</li>
     *   <li>各种撇号（弯引号、修饰字母撇号、反引号）统一为 ASCII {@code '}；</li>
     *   <li>剔除零宽字符、软连字符与控制字符（换行/制表由下一步的空白折叠吸收）；</li>
     *   <li>连续空白折叠为一个空格并去掉首尾空白。</li>
     * </ol>
     *
     * <p>{@code null} 归一化为 {@code ""}，保证调用方无需再判空。
     * 大小写、数字、CJK 字符原样保留。</p>
     *
     * @param raw 原始 OCR 文本，可为 null
     * @return 归一化后的文本；输入为 null 时返回空串
     */
    public static String clean(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= FULLWIDTH_START && c <= FULLWIDTH_END) {
                c -= FULLWIDTH_OFFSET;
            } else if (c == IDEOGRAPHIC_SPACE) {
                c = ' ';
            }
            if (Character.isISOControl(c) || isZeroWidth(c)) {
                continue;
            }
            sb.append(normalizeApostrophe(c));
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    /**
     * 该行是否值得送翻译模型。
     *
     * <p>纯数字、纯标点、纯符号（如 OCR 在图片纹理处误识别的 {@code R1M} 之外的
     * {@code ---}、{@code 2024/}）没有语义，送模型只会得到原样返回或幻觉译文，
     * 既浪费请求又可能在图片上画出无意义文字。至少含一个 Unicode 字母才送。</p>
     *
     * @param text 归一化后的文本
     * @return 含至少一个字母时返回 true
     */
    public static boolean isTranslatable(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 保守判断「文本是否已经是目标语言」，仅对中文目标生效。
     *
     * <p>中文有独立的文字系统，判定可靠：既无拉丁字母、又无假名/谚文时，
     * 这段文本已是中文，无需再送模型（模型对中文→中文常原样返回，
     * 既浪费请求又可能因「翻译腔」改写本已正确的文字）。</p>
     *
     * <p>英文、法文等共用拉丁字母的语言无法靠字符判断，一律返回 false，
     * 由流水线的逐块语言判定（{@code translation.units}）负责跳过，避免误判。</p>
     *
     * @param text       归一化后的文本
     * @param targetLang 目标语言代码
     * @return 目标为中文且文本显然已是中文时返回 true
     */
    public static boolean alreadyInTargetLanguage(String text, String targetLang) {
        if (targetLang == null || !targetLang.toLowerCase().startsWith("zh")) {
            return false;
        }
        if (!isTranslatable(text)) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isLetter(c)) {
                continue;
            }
            // 拉丁字母、日文假名、韩文谚文都说明这不是纯中文
            if (c < 0x250 || isKana(c) || isHangul(c)) {
                return false;
            }
        }
        return true;
    }

    /** 零宽字符：零宽空格/连接符、BOM、软连字符、词连接符。 */
    private static boolean isZeroWidth(char c) {
        return c == '\u200B' || c == '\u200C' || c == '\u200D'
                || c == '\uFEFF' || c == '\u00AD' || c == '\u2060';
    }

    /** 弯引号/修饰撇号/反引号统一为 ASCII 单引号（与术语表归一化口径一致）。 */
    private static char normalizeApostrophe(char c) {
        return c == '\u2018' || c == '\u2019' || c == '\u02BC' || c == '\u0060' ? '\'' : c;
    }

    /** 日文假名（平假名 / 片假名）。 */
    private static boolean isKana(char c) {
        return (c >= 0x3040 && c <= 0x30FF);
    }

    /** 韩文谚文音节与字母。 */
    private static boolean isHangul(char c) {
        return (c >= 0xAC00 && c <= 0xD7AF) || (c >= 0x1100 && c <= 0x11FF);
    }
}
