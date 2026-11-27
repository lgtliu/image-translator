package com.example.demo.edit;

import java.awt.Rectangle;

/**
 * 可编辑译文块：图上的一块文字，带着坐标、当前译文与全部绘制参数。
 *
 * <p>首次翻译时由 {@code ImageRenderService} 在绘制过程中产出——不是事后反推，
 * 而是「画到哪里、用了多大字号、什么颜色」当场记下来，因此拿这些块在擦除后的
 * 底图上重画，结果与原图一致。</p>
 *
 * <p>用户在前端改 {@code text} / {@code fontSize} / {@code visible} 后，
 * 由 {@code EditRenderService} 按同样的槽位规则重新排版，不会把译文烧死在像素里。</p>
 *
 * <p>坐标单位为像素，原点在图片左上角（与 {@link Rectangle} 一致）。</p>
 *
 * @param id       块标识（b0、b1…），前端提交修改时用它回指
 * @param original OCR 识别出的原文，仅供对照展示，不参与绘制
 * @param text     当前译文；空串表示不绘制（让该框留空）
 * @param x        文本框左上角横坐标
 * @param y        文本框左上角纵坐标
 * @param width    文本框宽度
 * @param height   文本框高度
 * @param fontSize 当前实际绘制字号（由绘制结果回写，用户可改）
 * @param capFont  字号上限（首次规划值；用户调大后同步抬高）
 * @param minFont  字号下限
 * @param maxLines 最多行数，超出用省略号收尾
 * @param align    对齐方式：LEFT / CENTER / RIGHT
 * @param colorRgb 前景色，0xRRGGBB
 * @param visible  是否绘制；false 时该框留空
 */
public record EditableBlock(
        String id,
        String original,
        String text,
        int x,
        int y,
        int width,
        int height,
        float fontSize,
        float capFont,
        float minFont,
        int maxLines,
        String align,
        int colorRgb,
        boolean visible) {

    /** 紧凑构造器：对齐方式缺省为左对齐，避免前端传入 null 时绘制分支踩空。 */
    public EditableBlock {
        align = align == null || align.isBlank() ? "LEFT" : align;
    }

    /** @return 该块的绘制框（原图坐标） */
    public Rectangle bounds() {
        return new Rectangle(x, y, width, height);
    }

    /** 该块是否具备绘制条件（可见、有译文、框足够大）。 */
    public boolean drawable() {
        return visible && text != null && !text.isBlank() && width >= 4 && height >= 4;
    }

    /**
     * 应用用户修改，返回新块（不可变对象，未改字段原样保留）。
     *
     * @param newText     新译文；null 表示不改
     * @param newFontSize 新字号；null 表示不改，且会被抬到不低于 1
     * @param newVisible  是否绘制；null 表示不改
     * @return 修改后的块
     */
    public EditableBlock patch(String newText, Float newFontSize, Boolean newVisible) {
        float size = newFontSize == null ? fontSize : Math.max(1f, newFontSize);
        // 用户把字号调大时，上限必须跟着抬高，否则重绘会被旧上限压回去
        float cap = newFontSize == null ? capFont : Math.max(capFont, size);
        return new EditableBlock(id,
                original,
                newText == null ? text : newText,
                x, y, width, height,
                size, cap, minFont, maxLines, align, colorRgb,
                newVisible == null ? visible : newVisible);
    }

    /** 绘制后把实际字号回写进块，前端输入框据此显示真实值。 */
    public EditableBlock withRenderedFontSize(float actual) {
        float size = actual > 0 ? actual : fontSize;
        return new EditableBlock(id, original, text, x, y, width, height,
                size, Math.max(capFont, size), minFont, maxLines, align, colorRgb, visible);
    }
}
