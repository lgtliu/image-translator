package com.example.demo.layout;

import com.example.demo.model.LineStructure;
import org.springframework.stereotype.Component;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;

/**
 * 槽位规划器（方案 3.3 / S6）。
 *
 * <p>字号由原行决定：上限 = min(行框高×1.05, 块最大字形×1.15)，下限 8px
 * （LABEL 9px）；行数上限 = floor(块高 / (字号×1.25))。这直接对应
 * P0-02（合并框高度撑出 400px 巨字）与 P0-03（无约束缩放后溢出压字）。</p>
 */
@Component
public class LayoutPlanner {

    /** 字号上限 / 块最大字形高（方案表6 layout.max-font-ratio）。 */
    private final double maxFontRatio;
    /** 最小可读字号 px（方案表6 layout.min-font-size）。 */
    private final float minFontSize;
    /** LABEL 类块的最小字号（方案 3.3）。 */
    private static final float LABEL_MIN_FONT = 9f;

    /** 是否按原图对齐方式锚定译文（第三批）。 */
    private final boolean alignmentEnabled;
    /** P1-2：竖排标签自动旋转配置。 */
    private final boolean verticalRotationEnabled;
    private final double verticalRotationMinRatio;
    private final int verticalRotationMinChars;
    private final int verticalRotationMaxChars;
    private final double verticalExpandRatio;
    private final float verticalMinFont;

    public LayoutPlanner(double maxFontRatio, float minFontSize) {
        this(maxFontRatio, minFontSize, true);
    }

    public LayoutPlanner(double maxFontRatio, float minFontSize, boolean alignmentEnabled) {
        this(maxFontRatio, minFontSize, alignmentEnabled, true, 2.2, 2, 12, 1.3, 9f);
    }

    /** P1-2 完整构造器（供 Spring 与需要自定义竖排行为的测试使用）。 */
    public LayoutPlanner(double maxFontRatio, float minFontSize, boolean alignmentEnabled,
                         boolean verticalRotationEnabled, double verticalRotationMinRatio,
                         int verticalRotationMinChars, int verticalRotationMaxChars,
                         double verticalExpandRatio, float verticalMinFont) {
        this.maxFontRatio = maxFontRatio;
        this.minFontSize = minFontSize;
        this.alignmentEnabled = alignmentEnabled;
        this.verticalRotationEnabled = verticalRotationEnabled;
        this.verticalRotationMinRatio = verticalRotationMinRatio;
        this.verticalRotationMinChars = verticalRotationMinChars;
        this.verticalRotationMaxChars = verticalRotationMaxChars;
        this.verticalExpandRatio = verticalExpandRatio;
        this.verticalMinFont = verticalMinFont;
    }

    /** Spring 构造：字号、对齐与竖排行为全部来自配置。 */
    @org.springframework.beans.factory.annotation.Autowired
    public LayoutPlanner(com.example.demo.config.LayoutProperties properties) {
        this(properties.getMaxFontRatio(), properties.getMinFontSize(), properties.isAlignmentEnabled(),
                properties.isVerticalRotationEnabled(), properties.getVerticalRotationMinRatio(),
                properties.getVerticalRotationMinChars(), properties.getVerticalRotationMaxChars(),
                properties.getVerticalExpandRatio(), properties.getVerticalMinFont());
    }

    /** 默认参数（方案表6 默认值），供测试与非 Spring 场景使用。 */
    public LayoutPlanner() {
        this(1.15, 8f, true);
    }

    /**
     * 为块内每一行生成绘制槽位。
     *
     * @param block      语义块
     * @param imageBounds 图片边界（裁剪越界框）
     * @return 与 block.rows() 一一对应的槽位列表
     */
    public List<TextSlot> planSlots(OcrBlock block, Rectangle imageBounds) {
        List<TextSlot> slots = new ArrayList<>();
        for (OcrRow row : block.rows()) {
            slots.add(planSlot(row, block, imageBounds));
        }
        return slots;
    }

    /** 为单行生成槽位（S6 plan）。 */
    public TextSlot planSlot(OcrRow row, OcrBlock block, Rectangle imageBounds) {
        Rectangle bounds = row.bounds().intersection(imageBounds);
        boolean vertical = eligibleVertical(row, block, bounds);
        /*
         * 竖排标签旋转后可用宽度 = 原框高度，可用高度 = 原框宽度，
         * 字号上限必须按短边（原框宽）算，否则 FRONT 会被压到 8px 以下。
         */
        float heightForCap = vertical ? bounds.width : bounds.height;
        float cap = (float) Math.min(heightForCap * 1.05,
                block.maxGlyphHeight() * maxFontRatio);
        float min = block.role() == BlockRole.LABEL ? LABEL_MIN_FONT : minFontSize;
        if (vertical) {
            min = Math.max(min, verticalMinFont);
        }
        int maxLines = vertical ? 1
                : Math.max(1, (int) Math.floor(block.bounds().height / (min * 1.25f)));
        LineStructure.Alignment alignment = alignmentEnabled
                ? alignmentOf(row.bounds(), block.bounds())
                : LineStructure.Alignment.LEFT;
        return new TextSlot(bounds, Math.max(cap, min), min, maxLines,
                alignment, vertical ? -90f : 0f);
    }

    /** P1-2：窄高短行才自动竖排；正文/长句不旋转。 */
    private boolean eligibleVertical(OcrRow row, OcrBlock block, Rectangle bounds) {
        if (!verticalRotationEnabled || row == null || block == null || bounds == null
                || block.rows().size() != 1 || bounds.width < 8 || bounds.height < 24) {
            return false;
        }
        String text = row.text();
        if (text == null) {
            return false;
        }
        int chars = text.replaceAll("\\s+", "").length();
        return chars >= verticalRotationMinChars && chars <= verticalRotationMaxChars
                && bounds.height >= bounds.width * verticalRotationMinRatio;
    }

    /** P1-2：竖排槽位是否允许纵向扩展（比例来自配置，调用方检查遮挡）。 */
    public Rectangle expandVerticalBounds(Rectangle bounds) {
        if (bounds == null || verticalExpandRatio <= 1) {
            return bounds;
        }
        int extra = (int) Math.round(bounds.height * (verticalExpandRatio - 1));
        return new Rectangle(bounds.x, bounds.y - extra, bounds.width,
                bounds.height + extra * 2);
    }

    /**
     * 行相对块外接框的对齐方式：左/右/居中边缘与块边缘的距离决定锚点。
     * 单行块（框即行框）天然左对齐，不改变旧行为。
     */
    private LineStructure.Alignment alignmentOf(Rectangle row, Rectangle block) {
        if (block == null || block.width <= 0) {
            return LineStructure.Alignment.LEFT;
        }
        int leftGap = row.x - block.x;
        int rightGap = (block.x + block.width) - (row.x + row.width);
        int tolerance = Math.max(4, (int) (block.width * 0.08));
        if (Math.abs(leftGap - rightGap) <= tolerance && leftGap > tolerance) {
            return LineStructure.Alignment.CENTER;
        }
        if (rightGap <= tolerance && leftGap > tolerance) {
            return LineStructure.Alignment.RIGHT;
        }
        return LineStructure.Alignment.LEFT;
    }

    /**
     * 跨行块的译文分配（方案 3.3）：按源行宽度比例把译文切成 rows.size() 段。
     *
     * <p>中文按标点与字符数切，英文按词切；每段独立适配字号。
     * 段落数与行数不一致时按行数截断/补空。</p>
     *
     * @param block      语义块（提供行框宽）
     * @param translated 块整体译文
     * @return 与行数一致的译文段列表
     */
    public List<String> splitTranslation(OcrBlock block, String translated) {
        List<OcrRow> rows = block.rows();
        if (translated == null || translated.isBlank()) {
            List<String> empty = new ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                empty.add("");
            }
            return empty;
        }
        if (rows.size() == 1) {
            return List.of(translated.trim());
        }
        // 权重 = 行框宽（中文按字符数近似），切分逻辑与渲染阶段还原行结构共用
        List<Double> weights = new ArrayList<>(rows.size());
        for (OcrRow row : rows) {
            weights.add((double) Math.max(1, row.bounds().width));
        }
        return TextBudgetSplitter.split(translated.trim(), weights);
    }
}
