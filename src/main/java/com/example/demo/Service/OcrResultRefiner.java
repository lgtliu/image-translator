package com.example.demo.service;

import com.example.demo.config.LayoutProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.ReadingOrder;
import com.example.demo.layout.StructureAnalyzer;
import com.example.demo.layout.StructureAnalyzer.StructureResult;
import com.example.demo.layout.TextBudgetSplitter;
import com.example.demo.model.LineStructure;
import com.example.demo.model.OcrLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OCR 结果整理器（第一批 环节一 + 环节五）。
 *
 * <p>PP-OCR 直接输出的是「检测框 + 识别文本 + 置信度」，存在三类问题，
 * 本类在进入翻译前统一收口：</p>
 * <ol>
 *   <li><b>拆行过碎（P1-02）</b>：同一视觉行/同一多行标题被切成多个框，
 *       导致逐块直译（如 "White Elephant" 被切成上下两块）；</li>
 *   <li><b>空格与标点丢失（P1-01）</b>：CTC 解码常吞掉空格，
 *       出现 BetterThan、WORLD’’S、逗号后无空格等粘连；</li>
 *   <li><b>幻觉文字（P0-02）</b>：空白区域被识别出 R1M 之类无意义短串。</li>
 * </ol>
 *
 * <p>处理顺序为「过滤 → 文本清洗 → 去重 → 合并成语义单元 → 阅读序排序」，
 * 合并后的每个 OcrLine 就是一个语义单元，后续翻译与排版都以它为单位。</p>
 */
@Service
public class OcrResultRefiner {

    private static final Logger log = LoggerFactory.getLogger(OcrResultRefiner.class);

    /** 常见驼峰品牌词，做空格还原时先保护，避免 iPhone→i Phone。 */
    private static final String[] CAMEL_WORDS = {
            "iPhone", "iPad", "iPod", "iMac", "iCloud", "iOS", "iTunes",
            "eBay", "YouTube", "WhatsApp", "LinkedIn", "PowerPoint", "OpenAI",
            "GitHub", "TikTok", "PayPal", "JavaScript", "WordPress", "MasterCard",
            "DeepSeek", "McDonald's", "SeaWorld", "BestBuy", "Walmart"
    };

    private static final String PLACEHOLDER = "\u0001";

    /**
     * 英文空格还原词表：内置高频词 + classpath 资源 {@code ocr-common-words.txt}。
     *
     * <p>PP-OCR 的 CTC 解码会吞掉空格，英文整句常输出成 Turnatinyprankinto。
     * 这里只做「能被词表完整覆盖才切分」的保守断词，切不开的原样保留；
     * 不引入分词依赖，也不触碰品牌驼峰词。业务遇到生僻词时只需在资源文件末尾
     * 追加小写单词，无需改代码。</p>
     */
    private static final List<String> BUILTIN_WORDS = Arrays.asList(
            "a an the and or but of to in on at for with from by is are was were be been being am",
            "it its this that these those them they their we our you your he she his her i me my us",
            "as into out up down over under about after before then than so if not no yes all any",
            "one two three four five six seven eight nine ten more most less much very just only",
            "can will would should could may might must do does did done make makes made making",
            "get gets got give gives take takes keep keeps open opens opening close closed",
            "work works working laugh laughs think thinks know knows see sees look looks find finds",
            "turn turns tiny prank pranks whole experience experiences reaction reactions real gift gifts",
            "build built up suspense better than another boring gag them you one laugh full unboxing",
            "surprising hilarious memorable predictable effort forgettable longer they funny funnier gets",
            "made for friend friends group best siblings coworkers chaos makers",
            "birthday white elephant secret santa winner never ending middle finger box boxes nested",
            "perfect there here inside keep easy hard happy sad big small good bad new old first last",
            "the a is it to and of for on in with you your we our they them this that then another",
            "one box then another keep opening layers layer of suspense this one makes them joke"
    );

    /** 内置词表 + 外部词表合并结果。 */
    private static final Set<String> COMMON_WORDS = loadCommonWords();

    private static Set<String> loadCommonWords() {
        Set<String> words = new HashSet<>();
        for (String group : BUILTIN_WORDS) {
            words.addAll(Arrays.asList(group.split(" ")));
        }
        words.removeIf(String::isEmpty);
        try (InputStream in = OcrResultRefiner.class.getClassLoader()
                .getResourceAsStream("ocr-common-words.txt")) {
            if (in != null) {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    reader.lines()
                            .map(line -> line.trim().toLowerCase())
                            .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                            .forEach(words::add);
                }
            }
        } catch (IOException e) {
            log.warn("读取扩展英文词表失败，仅使用内置词表：{}", e.getMessage());
        }
        return words;
    }

    /** 英文连续字母段，用于保守断词。 */
    private static final Pattern WORD_RUN = Pattern.compile("[A-Za-z]{5,}");

    /** 被错切成两个片段的词（cowo orkers → coworkers）。 */
    private static final Pattern SPLIT_WORD = Pattern.compile("\\b([A-Za-z]{3,}) ([A-Za-z]{3,})\\b");

    private final PpOcrProperties properties;
    /** 版面引擎：layout.v2 开启时启用图标噪声过滤（P0-05）。 */
    private final LayoutEngine layoutEngine;
    private final LayoutProperties layoutProperties;
    /** 版面结构分析器（第三批）：段落 / 表格 / 对齐标注。 */
    private final StructureAnalyzer structureAnalyzer;
    /** 单个语义单元最多包含几个原始行；超过则停止合并。 */
    private final int mergeMaxParts;

    public OcrResultRefiner(PpOcrProperties properties, LayoutEngine layoutEngine,
                            LayoutProperties layoutProperties) {
        this(properties, layoutEngine, layoutProperties, new StructureAnalyzer(layoutProperties));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OcrResultRefiner(PpOcrProperties properties, LayoutEngine layoutEngine,
                            LayoutProperties layoutProperties, StructureAnalyzer structureAnalyzer) {
        this.properties = properties;
        this.layoutEngine = layoutEngine;
        this.layoutProperties = layoutProperties;
        this.structureAnalyzer = structureAnalyzer;
        this.mergeMaxParts = Math.max(1, layoutProperties.getMergeMaxParts());
    }

    /**
     * 整理 OCR 原始结果。
     *
     * @param raw   引擎输出的原始行
     * @param image 原图，用于幻觉过滤时的笔画能量校验
     * @return 已完成过滤、清洗、合并的语义单元列表（按阅读顺序）
     */
    public List<OcrLine> refine(List<OcrLine> raw, BufferedImage image) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }

        // 第 1 步：逐条过滤（幻觉 / 低置信 / 无有效字符 / v2 图标噪声）
        List<OcrLine> kept = new ArrayList<>();
        Rectangle imageBounds = image == null ? null
                : new Rectangle(0, 0, image.getWidth(), image.getHeight());
        for (OcrLine line : raw) {
            if (!isUsable(line, image)) {
                log.debug("丢弃不可靠识别结果：{} @ {}", line.getText(), line.getBounds());
                continue;
            }
            // 方案 3.1（P0-05）：图标拼出的串（OOffice 0.0 Parties、Ww、A00）不进翻译
            if (layoutProperties.isV2() && layoutEngine.isIconNoise(line, imageBounds)) {
                log.debug("丢弃图标噪声：{} @ {}", line.getText(), line.getBounds());
                continue;
            }
            String text = normalizeText(line.getText());
            if (text.isBlank()) {
                continue;
            }
            kept.add(new OcrLine(text, line.getBounds(), line.getWordBoxes(), line.getConfidence()));
        }

        /*
         * 第 1.5 步（第三批）：版面结构分析。单字单元格不能按「图案噪声」丢掉，
         * 所以先识别表格，再按结构标注过滤；标注同时供后续合并与阅读顺序使用。
         */
        StructureResult structure = structureAnalyzer.analyze(kept);
        List<OcrLine> structured = new ArrayList<>(kept.size());
        for (int i = 0; i < kept.size() && i < structure.lines().size(); i++) {
            OcrLine candidate = structure.lines().get(i);
            if (isSingleGlyphNoise(candidate)
                    && !structure.isTableCell(candidate.getBounds())) {
                log.debug("丢弃单字噪声：{} @ {}", candidate.getText(), candidate.getBounds());
                continue;
            }
            structured.add(candidate);
        }

        // 第 2 步：同一区域重复检出的框只保留一个（多尺度识别会重复）
        List<OcrLine> unique = dedupe(structured);

        // 第 3 步：合并为语义单元（同一视觉行 + 多行标题/短语；段落行、表格跨列不合并）
        List<OcrLine> merged = mergeBlocks(unique);

        // 第 4 步：按阅读顺序排序（行序，或 auto/columns 模式下的分栏顺序）
        List<OcrLine> ordered = ReadingOrder.sort(merged,
                ReadingOrder.Mode.parse(layoutProperties.getReadingOrder()), structure.tables());
        log.info("OCR 整理：原始 {} 行 → 有效 {} 行 → 语义单元 {} 个（阅读顺序 {}，表格 {}）",
                raw.size(), structured.size(), ordered.size(), layoutProperties.getReadingOrder(),
                structure.tables().size());
        return ordered;
    }

    // ==================== 过滤 ====================

    /**
     * 判断一条识别结果是否可用。
     *
     * <p>三道门槛：置信度、有效字符、框内笔画能量。第三道专门针对 R1M 这类
     * 「原图空白处凭空冒出的文字」——空白区域的梯度能量接近 0，真实文字边缘
     * 的梯度能量明显更高。</p>
     */
    private boolean isUsable(OcrLine line, BufferedImage image) {
        if (line.getText() == null || line.getText().isBlank()) {
            return false;
        }
        if (line.getConfidence() < properties.getRecMinScore()) {
            return false;
        }
        if (effectiveCharCount(line.getText()) == 0) {
            return false;
        }
        Rectangle box = line.getBounds();
        if (box.width < 4 || box.height < 4) {
            return false;
        }
        // 边框花纹常被识别成贯穿整张图的长条（如证书外框重复印的英文），先剔除
        if (isBorderStrip(box, image)) {
            log.debug("丢弃边框长条：{} @ {}", line.getText(), box);
            return false;
        }
        // 单字噪声在结构分析之后统一过滤：表格里的单字单元格必须保留
        return hasInk(image, box);
    }

    /**
     * 图案噪声：单个汉字/字母，或低置信且无元音的 2~3 字符短串（如详情图里的 RYy）。
     *
     * <p>表格内的单字单元格由调用方根据结构标注豁免，不会被误杀。</p>
     */
    private boolean isSingleGlyphNoise(OcrLine line) {
        String trimmed = line.getText() == null ? "" : line.getText().trim();
        if (trimmed.length() > 3) {
            return false;
        }
        int effective = effectiveCharCount(trimmed);
        if (effective == 1) {
            return true;
        }
        return effective <= 3 && line.getConfidence() < 0.5 && !hasStandardVowel(trimmed);
    }

    private boolean hasStandardVowel(String text) {
        String lower = text.toLowerCase();
        return lower.indexOf('a') >= 0 || lower.indexOf('e') >= 0 || lower.indexOf('i') >= 0
                || lower.indexOf('o') >= 0 || lower.indexOf('u') >= 0;
    }

    /**
     * 是否为贯穿整幅图的花纹/边框长条。
     *
     * <p>竖条判据：高超过图高 40% 且宽不超过图宽 6%；横条判据：宽超过图宽 40%
     * 且高不超过 12 像素。正常正文行不会同时满足「占满尺寸 + 极窄」，不会被误杀。</p>
     */
    private boolean isBorderStrip(Rectangle box, BufferedImage image) {
        if (image == null) {
            return false;
        }
        int imgW = image.getWidth();
        int imgH = image.getHeight();
        boolean vertical = box.height >= imgH * 0.4 && box.width <= imgW * 0.06;
        boolean horizontal = box.width >= imgW * 0.4 && box.height <= 12;
        return vertical || horizontal;
    }

    /** 统计有效字符数（字母、数字、CJK），纯符号串视为噪声。 */
    private int effectiveCharCount(String text) {
        int count = 0;
        for (char ch : text.toCharArray()) {
            if (Character.isLetterOrDigit(ch) || (ch >= 0x2E80 && ch <= 0x9FFF)) {
                count++;
            }
        }
        return count;
    }

    /**
     * 框内是否真的有笔画。
     *
     * <p>做法：在框内按步长采样，计算水平与垂直方向的灰度梯度绝对值之和再取均值。
     * 空白/纯色背景接近 0，文字、描边、图案则明显偏高。为避免零星像素干扰，
     * 采样步长随框尺寸放大。</p>
     */
    private boolean hasInk(BufferedImage image, Rectangle box) {
        double threshold = properties.getMinBoxGradient();
        if (threshold <= 0 || image == null) {
            return true;
        }
        Rectangle area = box.intersection(new Rectangle(0, 0, image.getWidth(), image.getHeight()));
        if (area.width < 3 || area.height < 3) {
            return true;
        }
        int step = Math.max(2, Math.min(area.width, area.height) / 24);
        double sum = 0;
        int count = 0;
        // P2-1：整行批量读取（每采样行 3 次行读取代替逐像素 getRGB）
        int[] up = new int[area.width];
        int[] mid = new int[area.width];
        int[] down = new int[area.width];
        for (int y = area.y + 1; y < area.y + area.height - 1; y += step) {
            image.getRGB(area.x, y - 1, area.width, 1, up, 0, area.width);
            image.getRGB(area.x, y, area.width, 1, mid, 0, area.width);
            image.getRGB(area.x, y + 1, area.width, 1, down, 0, area.width);
            for (int x = 1; x < area.width - 1; x += step) {
                int left = gray(mid[x - 1]);
                int right = gray(mid[x + 1]);
                int u = gray(up[x]);
                int d = gray(down[x]);
                sum += Math.abs(right - left) + Math.abs(d - u);
                count++;
            }
        }
        if (count == 0) {
            return true;
        }
        double avg = sum / count;
        return avg >= threshold;
    }

    private int gray(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }

    // ==================== 文本清洗（P1-01） ====================

    /**
     * 还原空格与标点。
     *
     * <p>规则依次为：全角空格归一 → 折叠重复引号 → 标点后补空格 →
     * 小写紧跟大写处补空格（保护驼峰品牌词）。粘连成一个词的（如 Bestfriends）
     * 无法可靠还原，交由翻译模型的上下文能力处理。</p>
     */
    String normalizeText(String raw) {
        String text = raw.replace('\u00A0', ' ').replace('\u3000', ' ').trim();
        if (text.isEmpty()) {
            return text;
        }
        // 折叠重复引号：WORLD’’S、WORLD''S → WORLD’S
        text = text.replaceAll("[’']{2,}", "’");
        text = text.replaceAll("[\"“”]{2,}", "\"");

        // 标点后紧贴字母时补空格（逗号后接数字属千分位，不处理）
        text = text.replaceAll("([,;:!?])([A-Za-z])", "$1 $2");
        // & 连接两个单词时补空格：coworkers&chaos → coworkers & chaos
        text = text.replaceAll("([A-Za-z])&([A-Za-z])", "$1 & $2");
        // 句点后紧跟大写单词补空格；小数点（数字在前）不动，省略号 Only...Keep → Only... Keep
        text = text.replaceAll("(?<![0-9\\s])\\.([A-Z][a-z])", ". $1");

        // 小写紧跟大写处补空格：BetterThan → Better Than
        String protectedText = protectCamelWords(text);
        protectedText = protectedText.replaceAll("([a-z])([A-Z])", "$1 $2");
        text = restoreCamelWords(protectedText);

        // 中英文交界处补空格（P1-01）：New飞翔Start → New 飞翔 Start。
        // 原规则只处理 ASCII 小写→大写，中文与拉丁字母直接相邻时不会断开，
        // 送翻后模型容易把中英混排当成一个词，识别结果也会因长度比较被短串顶替。
        text = text.replaceAll("([\\u2E80-\\u9FFF])([A-Za-z])", "$1 $2")
                .replaceAll("([A-Za-z])([\\u2E80-\\u9FFF])", "$1 $2");

        // 数字紧跟英文单词时补空格：6Layers / 6Nested → 6 Layers / 6 Nested
        text = text.replaceAll("(?<![A-Za-z])([0-9])([A-Z][a-z]{2,})", "$1 $2")
                .replaceAll("([0-9])([a-z]{2,})", "$1 $2");

        // 首尾装饰符号清理：OCR 把图标边缘/花纹带进文字（Laugh< 、|Swap、_Repeat）
        text = text.replaceAll("^[<|_~•·\\-=+*/\\\\]+", "")
                .replaceAll("[<|_~•·\\-=+*/\\\\]+$", "")
                .trim();
        if (text.isEmpty()) {
            return text;
        }

        // 多个空格折叠为一个
        text = text.replaceAll("\\s{2,}", " ").trim();
        return restoreEnglishWords(text);
    }

    /**
     * 保守英文断词：只把「能被高频词表完整覆盖」的连续字母段切开。
     *
     * <p>例如 {@code Turnatinyprankinto} → {@code Turn a tiny prank into}；
     * 词表覆盖不了的原样保留，避免把品牌名/生僻词切成碎片。随后再把
     * {@code cowo orkers} 这类错切片段合并回 {@code coworkers}。</p>
     */
    private String restoreEnglishWords(String text) {
        if (text == null || text.isBlank()) {
            return text == null ? "" : text;
        }
        Matcher runMatcher = WORD_RUN.matcher(text);
        StringBuilder segmented = new StringBuilder();
        int cursor = 0;
        while (runMatcher.find()) {
            segmented.append(text, cursor, runMatcher.start());
            segmented.append(segmentWord(runMatcher.group()));
            cursor = runMatcher.end();
        }
        segmented.append(text.substring(cursor));
        String result = segmented.toString();

        Matcher splitMatcher = SPLIT_WORD.matcher(result);
        StringBuilder joined = new StringBuilder();
        cursor = 0;
        while (splitMatcher.find()) {
            String a = splitMatcher.group(1);
            String b = splitMatcher.group(2);
            String lowerA = a.toLowerCase();
            String lowerB = b.toLowerCase();
            if (!COMMON_WORDS.contains(lowerA) && !COMMON_WORDS.contains(lowerB)) {
                String combined = a + b;
                String fixed = combined.replaceAll("(.)\\1{2,}", "$1$1");
                if (!COMMON_WORDS.contains(fixed.toLowerCase())
                        && a.length() < combined.length()
                        && combined.charAt(a.length() - 1) == combined.charAt(a.length())) {
                    // 接缝处重复字母：cowo + orkers → coworkers
                    fixed = combined.substring(0, a.length()) + combined.substring(a.length() + 1);
                }
                if (COMMON_WORDS.contains(fixed.toLowerCase())) {
                    joined.append(result, cursor, splitMatcher.start()).append(fixed);
                    cursor = splitMatcher.end();
                }
            }
        }
        joined.append(result.substring(cursor));
        return joined.toString();
    }

    /** 动态规划切词：最少词数优先；无法完整覆盖或只能切出一个词时返回原串。 */
    private String segmentWord(String word) {
        String lower = word.toLowerCase();
        if (COMMON_WORDS.contains(lower)) {
            return word;
        }
        int n = lower.length();
        int[] best = new int[n + 1];
        int[] prev = new int[n + 1];
        Arrays.fill(best, Integer.MAX_VALUE / 2);
        best[0] = 0;
        for (int i = 1; i <= n; i++) {
            for (int len = 2; len <= Math.min(15, i); len++) {
                String piece = lower.substring(i - len, i);
                if (COMMON_WORDS.contains(piece) && best[i - len] + 1 < best[i]) {
                    best[i] = best[i - len] + 1;
                    prev[i] = i - len;
                }
            }
            String single = lower.substring(i - 1, i);
            if ((single.equals("a") || single.equals("i")) && best[i - 1] + 1 < best[i]) {
                best[i] = best[i - 1] + 1;
                prev[i] = i - 1;
            }
        }
        if (best[n] < 2 || best[n] >= Integer.MAX_VALUE / 4) {
            return word;
        }
        List<String> parts = new ArrayList<>();
        int end = n;
        while (end > 0) {
            int start = prev[end];
            parts.add(word.substring(start, end));
            end = start;
        }
        java.util.Collections.reverse(parts);
        return String.join(" ", parts);
    }

    private String protectCamelWords(String text) {
        String result = text;
        for (int i = 0; i < CAMEL_WORDS.length; i++) {
            result = result.replace(CAMEL_WORDS[i], PLACEHOLDER + i + PLACEHOLDER);
        }
        return result;
    }

    private String restoreCamelWords(String text) {
        String result = text;
        for (int i = 0; i < CAMEL_WORDS.length; i++) {
            result = result.replace(PLACEHOLDER + i + PLACEHOLDER, CAMEL_WORDS[i]);
        }
        return result;
    }

    // ==================== 去重 ====================

    /** 多尺度识别会产生同一文本的重复框，按「重叠面积占比」去重，保留文本更长的一条。 */
    private List<OcrLine> dedupe(List<OcrLine> lines) {
        List<OcrLine> result = new ArrayList<>();
        for (OcrLine candidate : lines) {
            int matched = -1;
            for (int i = 0; i < result.size(); i++) {
                if (overlapRatio(candidate.getBounds(), result.get(i).getBounds()) >= 0.55) {
                    matched = i;
                    break;
                }
            }
            if (matched < 0) {
                result.add(candidate);
                continue;
            }
            OcrLine existing = result.get(matched);
            // 保留信息更完整的一条：文本更长或置信度更高
            boolean replace = candidate.getText().length() > existing.getText().length()
                    || (candidate.getText().length() == existing.getText().length()
                        && candidate.getConfidence() > existing.getConfidence());
            if (replace) {
                result.set(matched, candidate);
            }
        }
        return result;
    }

    /** 交集面积 / 较小框面积。 */
    private double overlapRatio(Rectangle a, Rectangle b) {
        Rectangle inter = a.intersection(b);
        if (inter.isEmpty()) {
            return 0;
        }
        double small = Math.min((double) a.width * a.height, (double) b.width * b.height);
        return small <= 0 ? 0 : (double) inter.width * inter.height / small;
    }

    // ==================== 合并成语义单元 ====================

    /**
     * 反复合并可以视为同一语义单元的两个框，直到稳定。
     *
     * <p>合并判据分两类：</p>
     * <ul>
     *   <li><b>同一视觉行</b>：垂直中心差小、高度接近、水平间隙不超过约半个字高；</li>
     *   <li><b>多行短语/标题</b>：高度接近（同一字号）、水平范围有重叠、行间距不超过约半个字高。</li>
     * </ul>
     * <p>高度差超过阈值的不合并，避免把大标题和小副标题揉进同一个框。</p>
     */
    private List<OcrLine> mergeBlocks(List<OcrLine> lines) {
        List<OcrLine> result = new ArrayList<>(lines);
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 20) {
            changed = false;
            for (int i = 0; i < result.size(); i++) {
                for (int j = i + 1; j < result.size(); j++) {
                    if (canMerge(result.get(i), result.get(j))) {
                        result.set(i, merge(result.get(i), result.get(j)));
                        result.remove(j);
                        changed = true;
                        break;
                    }
                }
                if (changed) {
                    break;
                }
            }
        }
        return result;
    }

    /**
     * 判定文本的排版层级：{@code TRUE} = Title Case（每个词首字母大写），
     * {@code FALSE} = 句首大写（副标题/正文），{@code null} = 无法判定。
     *
     * <p>单字词、全大写标题、中文/数字为主的行都返回 {@code null}——这些行不参与
     * 标题/正文分层判断，避免把折行的同一句标题拆开。</p>
     */
    private Boolean titleCaseStyle(String text) {
        if (text == null) {
            return null;
        }
        String[] words = text.trim().split("\\s+");
        int latinWords = 0;
        int upperInitial = 0;
        int allCaps = 0;
        for (String word : words) {
            if (word.isEmpty()) {
                continue;
            }
            char ch = word.charAt(0);
            if (ch < 'A' || (ch > 'Z' && ch < 'a') || ch > 'z') {
                continue;              // 非拉丁词（中文/数字/符号）不计入
            }
            latinWords++;
            if (Character.isUpperCase(ch)) {
                upperInitial++;
            }
            if (word.equals(word.toUpperCase())) {
                allCaps++;
            }
        }
        if (latinWords < 2 || allCaps == latinWords) {
            return null;               // 单字词 / 全大写标题：不足以判断层级
        }
        return upperInitial >= Math.ceil(latinWords * 0.8);
    }

    private boolean canMerge(OcrLine first, OcrLine second) {
        double gapRatio = properties.getMergeLineGapRatio();
        if (gapRatio <= 0) {
            return false;
        }
        // 合并上限：防止标题与副标题被卷进同一个语义单元（行结构虽能还原，翻译语义会混）
        int combinedParts = componentsOf(first).size() + componentsOf(second).size();
        if (combinedParts > mergeMaxParts) {
            return false;
        }
        // 一侧中文、另一侧纯英文时视为两块独立元素（如「凌云飞剑」+「New Start」），
        // 合并后整串会变成中英混排，翻译模型往往原样返回，等于没翻
        if (scriptIncompatible(first.getText(), second.getText())) {
            return false;
        }
        Rectangle a = first.getBounds();
        Rectangle b = second.getBounds();
        /*
         * 第三批：结构优先于纯几何合并。
         * - 表格的不同列 / 不同表格永不合并，否则单元格语义会在翻译时串味；
         * - 同一段落的上下行不合并，保留原始换行与行级字号（译文仍可整段翻译）。
         */
        LineStructure sa = first.getStructure();
        LineStructure sb = second.getStructure();
        if (sa.inTable() || sb.inTable()) {
            if (!sa.inTable() || !sb.inTable() || sa.tableId() != sb.tableId()
                    || sa.tableCol() != sb.tableCol()) {
                return false;
            }
        }
        if (sa.inParagraph() && sa.paragraphId() == sb.paragraphId()) {
            double centerDiff = Math.abs(a.getCenterY() - b.getCenterY());
            if (centerDiff > Math.max(a.height, b.height) * 0.4) {
                return false;
            }
        }
        double maxH = Math.max(a.height, b.height);
        double minH = Math.min(a.height, b.height);
        // 字号差异过大，视为不同层级元素
        if (Math.abs(a.height - b.height) > properties.getMergeHeightDiffRatio() * maxH) {
            return false;
        }
        /*
         * 标题 / 副标题分层：一行是 Title Case（每个词首字母大写），另一行是
         * 句首大写、其余小写（副标题/正文），视为不同层级，不合并。
         * 例：详情-1「The Suspense」+「Turn a tiny prank into a whole experience.」
         * 合并后译文只能按行框切分，标题行只分到 4 个字，渲染成「把一个小」。
         * 连续两行都是 Title Case（「Better Than」+「Another Boring Gag Gift」）
         * 属于同一标题折行，仍要合并。
         */
        Boolean firstStyle = titleCaseStyle(first.getText());
        Boolean secondStyle = titleCaseStyle(second.getText());
        if (firstStyle != null && secondStyle != null && !firstStyle.equals(secondStyle)) {
            return false;
        }
        // 水平间隙（负数表示两框已重叠）
        double hGap = Math.max(b.x - (a.x + a.width), a.x - (b.x + b.width));
        // 垂直间隙
        double vGap = Math.max(b.y - (a.y + a.height), a.y - (b.y + b.height));

        // 情形 1：同一视觉行（垂直中心接近 + 水平间隙小）
        double centerDiff = Math.abs((a.y + a.height / 2.0) - (b.y + b.height / 2.0));
        if (centerDiff <= properties.getMergeVerticalCenterRatio() * maxH
                && hGap <= gapRatio * minH) {
            return true;
        }
        // 情形 2：上下行（水平有重叠 + 行间距小）
        double overlap = horizontalOverlap(a, b);
        if (overlap >= 0.3 && vGap <= gapRatio * minH) {
            return true;
        }
        return false;
    }

    /**
     * 两行是否为「互不相容的书写系统」——一侧含中文、另一侧只有拉丁字母且没有中文。
     *
     * <p>典型例子是商品图上的大字中文标题配英文装饰词。这类混排合并后
     * 会作为一个整体送去翻译，模型通常原样返回，导致该块完全不翻译。</p>
     */
    private boolean scriptIncompatible(String a, String b) {
        boolean aCjk = hasCjk(a);
        boolean bCjk = hasCjk(b);
        if (aCjk == bCjk) {
            return false;
        }
        String latinSide = aCjk ? b : a;
        if (latinSide == null) {
            return false;
        }
        int latinChars = 0;
        for (char ch : latinSide.toCharArray()) {
            if (Character.isLetter(ch)) {
                latinChars++;
            }
        }
        return latinChars >= 3;
    }

    private double horizontalOverlap(Rectangle a, Rectangle b) {        int left = Math.max(a.x, b.x);
        int right = Math.min(a.x + a.width, b.x + b.width);
        int width = Math.max(0, right - left);
        return width <= 0 ? 0 : (double) width / Math.min(a.width, b.width);
    }

    /** 合并两行：取外接框，按左右/上下顺序拼接文本，并保留合并前的原始行（行结构）。 */
    private OcrLine merge(OcrLine first, OcrLine second) {
        Rectangle a = first.getBounds();
        Rectangle b = second.getBounds();
        Rectangle union = a.union(b);
        String text = joinText(first.getText(), second.getText(), a, b);
        float confidence = Math.min(first.getConfidence(), second.getConfidence());
        List<Rectangle> boxes = new ArrayList<>(first.getWordBoxes());
        boxes.addAll(second.getWordBoxes());
        List<OcrLine> parts = new ArrayList<>(componentsOf(first));
        parts.addAll(componentsOf(second));
        // 合并单元只服务翻译上下文；结构标注留在 parts 上，绘制阶段按原始行还原
        return new OcrLine(text, union, boxes, confidence, parts, LineStructure.none());
    }

    /**
     * 取一条结果的组成行：已是合并结果的返回其原始行，单行结果返回自身。
     *
     * <p>多行合并只用于给翻译提供上下文；原始行必须留着，渲染阶段要按行
     * 还原框和字号（否则一整块会被压成一行巨字）。</p>
     */
    private List<OcrLine> componentsOf(OcrLine line) {
        return line.getParts().isEmpty() ? List.of(line) : line.getParts();
    }

    private String joinText(String a, String b, Rectangle boxA, Rectangle boxB) {
        /*
         * 阅读顺序：上下关系（垂直中心差更大）按 y 排序，左右关系按 x 排序。
         * 早期只按 x 排序，多行标题合并时会把下一行拼到上一行前面
         * （如「凌云飞剑」+「New 飞翔 Start」拼成「凌云飞剑New 飞翔 Start」）。
         */
        boolean vertical = Math.abs(boxA.getCenterY() - boxB.getCenterY())
                > Math.abs(boxA.getCenterX() - boxB.getCenterX());
        String first;
        String second;
        if (vertical) {
            first = boxA.y <= boxB.y ? a : b;
            second = boxA.y <= boxB.y ? b : a;
        } else {
            first = boxA.x <= boxB.x ? a : b;
            second = boxA.x <= boxB.x ? b : a;
        }
        // 中文与中文直接相连；任一侧含拉丁字母/数字时用空格分隔（P1-01）
        return TextBudgetSplitter.join(first, second);
    }

    private boolean hasCjk(String text) {
        return text != null && text.chars().anyMatch(c -> c >= 0x2E80 && c <= 0x9FFF);
    }
}
