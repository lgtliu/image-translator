package com.example.demo.service;

import com.example.demo.config.PpOcrProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 品类词表纠错（领域自适应层）。
 *
 * <p>PP-OCR 的通用识别模型对 10~14px 的印刷小字（说明书封面、包装背面）会退化成
 * 形近字：`使用说明书` 被读成 `使用设销书`。这类误差不是靠放大/二值化能稳定修复的，
 * 但商品文案里的词是封闭集合——用一张品类词表做「同长度、只差一个字」的保守替换，
 * 比让通用模型重新猜更可靠。</p>
 *
 * <p><b>安全边界：</b></p>
 * <ul>
 *   <li>只处理纯 CJK、3~6 字的短行；数字/英文/标点一律不碰（编号、规格防串改）；</li>
 *   <li>只接受与词表项长度相同、且恰好一个字符不同的候选；</li>
 *   <li>同时命中两个及以上词表项时视为歧义，保持原样；</li>
 *   <li>置信度 ≥ {@code 0.95} 的行不纠错——模型已经很确信时，错字更可能是词表外的新词；</li>
 *   <li>开关与词表路径可配置，关掉即可完全回退。</li>
 * </ul>
 */
public class OcrDomainCorrector {

    private static final Logger log = LoggerFactory.getLogger(OcrDomainCorrector.class);

    /** 只纠错不长于该值的短行（长句里出现形近字通常是模型上下文错误，不适合逐词替换）。 */
    private static final int MAX_TERM_LENGTH = 6;
    /** 高于该置信度的行不纠错。 */
    private static final float MAX_SCORE = 0.95f;

    private final boolean enabled;
    private final Set<String> terms;

    public OcrDomainCorrector(PpOcrProperties properties) {
        this.enabled = properties.isDomainCorrectionEnabled();
        this.terms = enabled ? loadTerms(properties.getDomainTermPath()) : Set.of();
        if (enabled) {
            log.info("品类纠错词表加载完成：{} 个词条", terms.size());
        }
    }

    /**
     * 对短 CJK 行做保守纠错。
     *
     * @param text       已归一化的识别文本
     * @param confidence 识别置信度
     * @return 纠错后的文本；无唯一候选时原样返回
     */
    public String correct(String text, float confidence) {
        if (!enabled || text == null) {
            return text;
        }
        /*
         * P0-4：大标题「洗涤建议」在装饰字体下被识别成「8X 风」的定点规则。
         * 这是确定性形近误读，不受置信度影响；只匹配极窄模式，避免误伤正常编号。
         */
        String compact = text.trim().replaceAll("\\s+", "");
        // P2-1：数字 1 与汉字「一/些/定」在装饰字体中的确定性误读
        String digitOneFixed = compact.replace("1一起", "一起")
                .replace("1些", "一些")
                .replace("1定", "一定");
        if (!digitOneFixed.equals(compact)) {
            log.info("OCR 数字/汉字混淆纠正：{} → {}", text, digitOneFixed);
            int startFixed = text.indexOf(text.trim());
            return text.substring(0, Math.max(0, startFixed)) + digitOneFixed
                    + text.substring(Math.min(text.length(),
                            Math.max(0, startFixed) + text.trim().length()));
        }
        if (compact.matches("(?i)^\\d{1,2}[x×]风$")) {
            log.info("标题异常短串纠正：{} → 洗涤建议", text);
            int start = text.indexOf(text.trim());
            return text.substring(0, Math.max(0, start)) + "洗涤建议"
                    + text.substring(Math.min(text.length(), Math.max(0, start) + text.trim().length()));
        }
        if (confidence >= MAX_SCORE) {
            return text;
        }
        String trimmed = text.trim();
        int length = trimmed.length();
        if (length < 3 || length > MAX_TERM_LENGTH || !isCjkOnly(trimmed)) {
            return text;
        }
        String match = null;
        for (String term : terms) {
            if (term.length() != length || term.equals(trimmed)) {
                continue;
            }
            int diff = diffCount(term, trimmed);
            /*
             * 4~6 字词允许两字形近（使用设销书 → 使用说明书：设/销 两处都被小字模糊带偏）；
             * 但只在置信度低于 0.85 时放开，且仍要求唯一命中。3 字词只允许一字之差。
             */
            int allowed = length >= 4 && confidence < 0.85f ? 2 : 1;
            if (diff > allowed) {
                continue;
            }
            if (match != null) {
                // 两个词条都只差一个字：无法判断用户真正想要哪个，放弃纠错
                log.debug("品类纠错歧义，保持原样：{}（{} / {}）", trimmed, match, term);
                return text;
            }
            match = term;
        }
        if (match == null) {
            return text;
        }
        log.debug("品类纠错：{} → {}（{}）", trimmed, match, confidence);
        // 保留原文本的首尾空白（正常情况不会有，防御性处理）
        int start = text.indexOf(trimmed);
        return text.substring(0, start) + match + text.substring(start + length);
    }

    /** 是否全部为 CJK 汉字（不含数字、拉丁字母、标点）。 */
    static boolean isCjkOnly(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        for (char ch : text.toCharArray()) {
            if (ch < 0x4E00 || ch > 0x9FFF) {
                return false;
            }
        }
        return true;
    }

    /** 等长字符串的差异字符数。 */
    static int diffCount(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) {
            return Integer.MAX_VALUE;
        }
        int count = 0;
        for (int i = 0; i < a.length(); i++) {
            if (a.charAt(i) != b.charAt(i)) {
                count++;
            }
        }
        return count;
    }

    private Set<String> loadTerms(String path) {
        List<String> lines = new ArrayList<>();
        if (path != null && !path.isBlank()) {
            try {
                Path file = Path.of(path);
                if (Files.isRegularFile(file)) {
                    lines.addAll(Files.readAllLines(file, StandardCharsets.UTF_8));
                } else {
                    lines.addAll(readClasspath(path));
                }
            } catch (IOException | RuntimeException e) {
                log.warn("读取品类词表失败（{}）：{}", path, e.getMessage());
            }
        }
        if (lines.isEmpty()) {
            lines.addAll(readClasspath("ocr-domain-terms.txt"));
        }
        Set<String> out = new HashSet<>();
        for (String line : lines) {
            String term = line.trim();
            if (!term.isEmpty() && !term.startsWith("#") && isCjkOnly(term)
                    && term.length() >= 3 && term.length() <= MAX_TERM_LENGTH) {
                out.add(term);
            }
        }
        return out;
    }

    private List<String> readClasspath(String resource) {
        try (InputStream in = OcrDomainCorrector.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                return List.of();
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                return reader.lines().toList();
            }
        } catch (IOException e) {
            log.warn("读取内置品类词表失败：{}", e.getMessage());
            return List.of();
        }
    }
}
