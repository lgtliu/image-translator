package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 版面 v2 配置，对应 {@code image-translation.layout.*}（方案表6）。
 */
@Component
@ConfigurationProperties(prefix = "image-translation.layout")
public class LayoutProperties {

    /** 版面 v2 开关（方案阶段2）：关闭时保持旧的合并框渲染行为。 */
    private boolean v2 = false;

    /** 字号上限 / 原字形高度。 */
    private double maxFontRatio = 1.15;

    /** 最小可读字号（px）。 */
    private float minFontSize = 8;

    /** 放不下时截断加省略号。 */
    private boolean ellipsis = true;

    /**
     * 阅读顺序：{@code rows}（一律先上后下，旧行为）、{@code columns}（强制按栏）、
     * {@code auto}（满足分栏判据时按栏，否则按行）。
     */
    private String readingOrder = "rows";

    // ================= 结构还原（第三批：段落 / 表格 / 对齐） =================

    /** 版面结构分析总开关；关闭时退回第二批行为（无段落、表格、对齐标注）。 */
    private boolean structureEnabled = true;

    /** 多少行连续的等宽、齐头、紧邻文本才判定为一个段落。 */
    private int paragraphMinLines = 3;

    /** 表格检测总开关；关闭时表格单元格按普通行处理。 */
    private boolean tableDetection = true;

    /** 表格至少需要的行数。 */
    private int tableMinRows = 2;

    /** 是否按原图对齐方式锚定译文（右对齐/居中译文缩短后仍贴在右侧/中间）。 */
    private boolean alignmentEnabled = true;

    /** 是否把居中/大字号的多行标题也当作段落（开启后标题逐行独立翻译）。 */
    private boolean paragraphIncludeTitles = false;

    /** 一个合并语义单元最多保留几个原始行；超过则不再合并（标题与副标题可分开翻译）。 */
    private int mergeMaxParts = 4;

    /** P1-1：TITLE 或大字号短块允许向左右扩宽，最大比例（相对原框宽）。 */
    private double titleExpandMaxRatio = 0.6;

    /** P1-1：标题扩宽区域的最低同色率；颜色杂乱说明压到图形，禁止扩宽。 */
    private double titleExpandMinSameColorRatio = 0.85;

    /** P1-2：孤立窄高标签自动旋转 -90°；0 关闭。 */
    private boolean verticalRotationEnabled = true;

    /** P1-2：高宽比超过该阈值才考虑竖排旋转。 */
    private double verticalRotationMinRatio = 2.2;

    /** P1-2：竖排标签最小字符数（单字不旋转）。 */
    private int verticalRotationMinChars = 2;

    /** P1-2：竖排标签允许的最大字符数，超过视为正文而非标签。 */
    private int verticalRotationMaxChars = 12;

    /** P1-2：竖排标签可纵向扩展的比例（上下各 1.3×）。 */
    private double verticalExpandRatio = 1.3;

    /** P1-2：竖排标签的最小字号；低于该值停止绘制并告警。 */
    private float verticalMinFont = 9f;

    public boolean isV2() {
        return v2;
    }

    public void setV2(boolean v2) {
        this.v2 = v2;
    }

    public double getMaxFontRatio() {
        return maxFontRatio;
    }

    public void setMaxFontRatio(double maxFontRatio) {
        this.maxFontRatio = maxFontRatio;
    }

    public float getMinFontSize() {
        return minFontSize;
    }

    public void setMinFontSize(float minFontSize) {
        this.minFontSize = minFontSize;
    }

    public boolean isEllipsis() {
        return ellipsis;
    }

    public void setEllipsis(boolean ellipsis) {
        this.ellipsis = ellipsis;
    }

    public String getReadingOrder() {
        return readingOrder;
    }

    public void setReadingOrder(String readingOrder) {
        this.readingOrder = readingOrder;
    }

    public boolean isStructureEnabled() {
        return structureEnabled;
    }

    public void setStructureEnabled(boolean structureEnabled) {
        this.structureEnabled = structureEnabled;
    }

    public int getParagraphMinLines() {
        return paragraphMinLines;
    }

    public void setParagraphMinLines(int paragraphMinLines) {
        this.paragraphMinLines = paragraphMinLines;
    }

    public boolean isTableDetection() {
        return tableDetection;
    }

    public void setTableDetection(boolean tableDetection) {
        this.tableDetection = tableDetection;
    }

    public int getTableMinRows() {
        return tableMinRows;
    }

    public void setTableMinRows(int tableMinRows) {
        this.tableMinRows = tableMinRows;
    }

    public boolean isAlignmentEnabled() {
        return alignmentEnabled;
    }

    public void setAlignmentEnabled(boolean alignmentEnabled) {
        this.alignmentEnabled = alignmentEnabled;
    }

    public boolean isParagraphIncludeTitles() {
        return paragraphIncludeTitles;
    }

    public void setParagraphIncludeTitles(boolean paragraphIncludeTitles) {
        this.paragraphIncludeTitles = paragraphIncludeTitles;
    }

    public int getMergeMaxParts() {
        return mergeMaxParts;
    }

    public void setMergeMaxParts(int mergeMaxParts) {
        this.mergeMaxParts = mergeMaxParts;
    }

    public double getTitleExpandMaxRatio() {
        return titleExpandMaxRatio;
    }

    public void setTitleExpandMaxRatio(double titleExpandMaxRatio) {
        this.titleExpandMaxRatio = titleExpandMaxRatio;
    }

    public double getTitleExpandMinSameColorRatio() {
        return titleExpandMinSameColorRatio;
    }

    public void setTitleExpandMinSameColorRatio(double titleExpandMinSameColorRatio) {
        this.titleExpandMinSameColorRatio = titleExpandMinSameColorRatio;
    }

    public boolean isVerticalRotationEnabled() {
        return verticalRotationEnabled;
    }

    public void setVerticalRotationEnabled(boolean verticalRotationEnabled) {
        this.verticalRotationEnabled = verticalRotationEnabled;
    }

    public double getVerticalRotationMinRatio() {
        return verticalRotationMinRatio;
    }

    public void setVerticalRotationMinRatio(double verticalRotationMinRatio) {
        this.verticalRotationMinRatio = verticalRotationMinRatio;
    }

    public int getVerticalRotationMinChars() {
        return verticalRotationMinChars;
    }

    public void setVerticalRotationMinChars(int verticalRotationMinChars) {
        this.verticalRotationMinChars = verticalRotationMinChars;
    }

    public int getVerticalRotationMaxChars() {
        return verticalRotationMaxChars;
    }

    public void setVerticalRotationMaxChars(int verticalRotationMaxChars) {
        this.verticalRotationMaxChars = verticalRotationMaxChars;
    }

    public double getVerticalExpandRatio() {
        return verticalExpandRatio;
    }

    public void setVerticalExpandRatio(double verticalExpandRatio) {
        this.verticalExpandRatio = verticalExpandRatio;
    }

    public float getVerticalMinFont() {
        return verticalMinFont;
    }

    public void setVerticalMinFont(float verticalMinFont) {
        this.verticalMinFont = verticalMinFont;
    }
}
