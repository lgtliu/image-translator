package com.example.demo.layout;

import com.example.demo.model.OcrLine;
import org.springframework.stereotype.Component;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 版面结构构建器（方案 3.1 / S3）。
 *
 * <p>核心原则：<b>合并只解决「翻译上下文」，不解决「绘制范围」</b>。
 * 旧实现把多行标题压扁成一个合并框（OcrLine），行高、行数、原始字号
 * 在合并时全部丢失，渲染只能从合并框高度推算字号，400px 高的块自然
 * 得到 400px 的字（P0-02）。本类只把「同一视觉行」的碎框并成一行，
 * 上下行只分组为块、保留每行的原始框。</p>
 *
 * <p>图标过滤也在这层完成（P0-05）：「OOffice 0.0 Parties」这类由图标
 * 拼出的串不该进入翻译。</p>
 */
@Component
public class TextBlockBuilder {

    /** 块分组判据：上下行字号差超过较大行高的 35% 即视为不同层级。 */
    private static final double HEIGHT_DIFF_RATIO = 0.35;
    /** 块分组判据：水平重叠占比下限。 */
    private static final double H_OVERLAP_MIN = 0.3;
    /** 块分组判据：垂直间隙上限（相对较小行高）。 */
    private static final double V_GAP_RATIO = 0.45;

    private final ScriptDetector scriptDetector;

    public TextBlockBuilder(ScriptDetector scriptDetector) {
        this.scriptDetector = scriptDetector;
    }

    /**
     * 把已按阅读序排序的行分组为语义块，保留每行的原始框。
     *
     * @param lines       OCR 整理后的行（同一视觉行已合并）
     * @param imageHeight 图片高度（角色判定用）
     * @return 语义块列表（含块级源语言）
     */
    public List<OcrBlock> build(List<OcrLine> lines, int imageHeight) {
        List<OcrBlock> blocks = new ArrayList<>();
        for (BlockGroup group : buildGrouped(lines, imageHeight)) {
            blocks.add(group.block());
        }
        return blocks;
    }

    /**
     * 分组并同时记录每个块覆盖的行索引（对齐渲染循环）。
     *
     * @param lines       OCR 整理后的行
     * @param imageHeight 图片高度
     * @return 块 + 行索引列表
     */
    public List<BlockGroup> buildGrouped(List<OcrLine> lines, int imageHeight) {
        List<List<OcrLine>> groups = new ArrayList<>();
        for (OcrLine line : lines) {
            List<OcrLine> group = groups.isEmpty() ? null : groups.get(groups.size() - 1);
            if (group != null && sameBlock(group, line)) {
                group.add(line);
            } else {
                groups.add(new ArrayList<>(List.of(line)));
            }
        }
        List<BlockGroup> result = new ArrayList<>();
        int index = 0;
        int lineCursor = 0;
        for (List<OcrLine> g : groups) {
            List<OcrRow> rows = g.stream().map(this::toRow).toList();
            List<Integer> indexes = new ArrayList<>();
            for (int k = 0; k < g.size(); k++) {
                indexes.add(lineCursor++);
            }
            OcrBlock draft = new OcrBlock("b" + index, rows, union(g), null, "");
            BlockRole role = scriptDetector.roleOf(draft, imageHeight);
            String lang = scriptDetector.detect(draft);
            result.add(new BlockGroup(new OcrBlock(draft.id(), rows, draft.bounds(), role, lang), indexes));
            index++;
        }
        return result;
    }

    /** 块 + 其覆盖的行索引。 */
    public record BlockGroup(OcrBlock block, List<Integer> lineIndexes) {
    }

    /** OcrLine → OcrRow：字形高按框高 × 0.62 估计（方案 2.3）。 */
    private OcrRow toRow(OcrLine line) {
        Rectangle bounds = line.getBounds();
        return new OcrRow(line.getText(), bounds, line.getConfidence(),
                (float) (bounds.height * 0.62));
    }

    /** 上下行是否属于同一块（S3 sameBlock）。 */
    private boolean sameBlock(List<OcrLine> group, OcrLine next) {
        OcrLine last = group.get(group.size() - 1);
        Rectangle a = last.getBounds();
        Rectangle b = next.getBounds();
        double maxH = Math.max(a.height, b.height);
        double minH = Math.min(a.height, b.height);
        if (Math.abs(a.height - b.height) > HEIGHT_DIFF_RATIO * maxH) {
            return false;                                   // 字号层级不同
        }
        double overlap = horizontalOverlap(a, b);
        double vGap = Math.max(0, Math.max(b.y - (a.y + a.height), a.y - (b.y + b.height)));
        return overlap >= H_OVERLAP_MIN && vGap <= V_GAP_RATIO * minH;   // 紧邻的上下行
    }

    /** 交集宽度 / 较小框宽度。 */
    private double horizontalOverlap(Rectangle a, Rectangle b) {
        int left = Math.max(a.x, b.x);
        int right = Math.min(a.x + a.width, b.x + b.width);
        int width = Math.max(0, right - left);
        return width <= 0 ? 0 : (double) width / Math.min(a.width, b.width);
    }

    private Rectangle union(List<OcrLine> lines) {
        Rectangle out = lines.get(0).getBounds();
        for (int i = 1; i < lines.size(); i++) {
            out = out.union(lines.get(i).getBounds());
        }
        return out;
    }

    // ==================== 图标过滤（P0-05） ====================

    /**
     * 图标噪声过滤（方案 3.1）：在现有置信度/有效字符/梯度判据之外新增三条判据，
     * 用于挡住「OOffice 0.0 Parties」「Ww」「A00」这类由图标拼出的串。
     *
     * @param line        待检查的行
     * @param imageBounds 图片边界
     * @return true 表示该行是图标噪声，应丢弃
     */
    public boolean isIconNoise(OcrLine line, Rectangle imageBounds) {
        String text = line.getText() == null ? "" : line.getText().trim();
        Rectangle box = line.getBounds();
        float confidence = line.getConfidence();

        // 判据一（形状）：宽高比极端且面积小于图面积 2%、置信度低，视为装饰条。
        // 加置信度门槛：正常单行文本宽高比也常超 6:1（如 400×60），只有低置信
        // 的极端框才是图标/花纹（实测图标串置信度普遍 <0.5）
        boolean extremeShape = box.width > 6 * box.height || box.height > 6 * box.width;
        double areaRatio = (double) box.width * box.height
                / Math.max(1, (double) imageBounds.width * imageBounds.height);
        if (extremeShape && areaRatio < 0.02 && confidence < 0.6) {
            return true;
        }

        int effective = effectiveCharCount(text);
        if (effective == 0) {
            return true;
        }

        // 判据二（字符集）：全大写+数字符号混排、无空格无小写、置信度低 → 图标串
        boolean hasLower = text.chars().anyMatch(Character::isLowerCase);
        boolean hasUpper = text.chars().anyMatch(Character::isUpperCase);
        boolean hasDigitOrSymbol = text.chars().anyMatch(c -> !Character.isLetter(c) && !Character.isSpaceChar(c));
        boolean hasSpace = text.chars().anyMatch(Character::isSpaceChar);
        if (hasUpper && !hasLower && !hasSpace && hasDigitOrSymbol && confidence < 0.6) {
            return true;
        }

        // 判据三（两字符噪声）：有效字符 ≤2、不含元音、置信度 <0.7（如 Ww、A00）
        if (effective <= 2 && confidence < 0.7 && !containsVowel(text)) {
            return true;
        }

        /*
         * 判据四（重复笔画 / 纯符号图标）：置信度不设门槛。
         * 图标、花纹、装饰点画被识别成「Ww」「ww」「0_0」时，PP-OCR 对重复笔画
         * 往往给出很高置信度（实测 0.8+），判据三的置信度门槛拦不住，这些串会被
         * 当成正文送翻，渲染出一段莫名其妙的文字盖住图标。
         * 只看两种形状，避免误杀正常短标签（VS、OK、24、3D 都不命中）：
         * - 忽略大小写后所有字母都相同（Ww / ww / OOO）；
         * - 不含任何字母却含非数字符号（0_0 / // / ••）。
         */
        if (effective <= 4) {
            String letters = text.replaceAll("[^A-Za-z]", "");
            boolean noLetter = letters.isEmpty();
            boolean repeatedLetter = !noLetter
                    && letters.toLowerCase().chars().distinct().count() == 1
                    && letters.length() >= 2;
            boolean symbolJunk = noLetter && text.chars()
                    .anyMatch(c -> !Character.isLetterOrDigit(c) && !Character.isSpaceChar(c));
            if (repeatedLetter || symbolJunk) {
                return true;
            }
            /*
             * 判据五（中文重复字形）：图形被识别成同一汉字重复（森宝详情-3 的红色
             * 虚线箭头 → 「品品」），置信度同样可能很高。与拉丁重复串对称处理：
             * 去掉非汉字后只剩 2~4 个完全相同汉字时判为图标噪声。
             * 正常中文标签（「谢谢」「人人」）也是重复字，但它们是真实语义；
             * 用「框落在图片主体上 + 原文极短」进一步约束：
             * 面积占比 <1.5% 的重复汉字框视为图案（商品图上的箭头/花纹）。
             */
            String hanzi = text.replaceAll("[^\\u4e00-\\u9fff]", "");
            if (hanzi.length() >= 2 && hanzi.length() <= 4
                    && hanzi.chars().distinct().count() == 1 && areaRatio < 0.015) {
                return true;
            }
        }
        return false;
    }

    private int effectiveCharCount(String text) {
        int count = 0;
        for (char ch : text.toCharArray()) {
            if (Character.isLetterOrDigit(ch) || (ch >= 0x2E80 && ch <= 0x9FFF)) {
                count++;
            }
        }
        return count;
    }

    private boolean containsVowel(String text) {
        String lower = text.toLowerCase();
        return lower.indexOf('a') >= 0 || lower.indexOf('e') >= 0 || lower.indexOf('i') >= 0
                || lower.indexOf('o') >= 0 || lower.indexOf('u') >= 0;
    }
}
