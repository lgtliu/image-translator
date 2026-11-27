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
}
