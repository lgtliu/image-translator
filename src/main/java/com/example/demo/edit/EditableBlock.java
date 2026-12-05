package com.example.demo.edit;

import java.awt.Rectangle;

/**
 * 可编辑译文块：图上的一块文字，带着坐标、当前译文与全部绘制参数。
 *
 * <p>首次翻译时由 {@code ImageRenderService} 在绘制过程中产出——不是事后反推，
 * 而是「画到哪里、用了多大字号、什么颜色」当场记下来，因此拿这些块在擦除后的
 * 底图上重画，结果与原图一致。</p>
 *
 * <p>用户在前端改 {@code text} / {@code fontSize} / {@code visible}，
 * 或拖拽改变 {@code x} / {@code y}、缩放改变 {@code width}/{@code height}/{@code fontSize}、
 * 旋转改变 {@code rotation} 后，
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
 * @param rotation 旋转角度（度，顺时针为正，绕文本框中心）；0 表示不旋转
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
        boolean visible,
        float rotation) {

    /** 紧凑构造器：对齐缺省为左对齐、旋转归一化到 [-180, 180)，绘制分支不会踩空。 */
    public EditableBlock {
        align = align == null || align.isBlank() ? "LEFT" : align;
        rotation = normalizeRotation(rotation);
    }

    /** 兼容旧调用的 14 参构造器：旋转默认 0（首次渲染的块都不旋转）。 */
    public EditableBlock(String id, String original, String text, int x, int y,
                         int width, int height, float fontSize, float capFont, float minFont,
                         int maxLines, String align, int colorRgb, boolean visible) {
        this(id, original, text, x, y, width, height, fontSize, capFont, minFont,
                maxLines, align, colorRgb, visible, 0f);
    }

    /** 角度归一化：非有限值归零，等价角度折到 [-180, 180)，保证前后端显示一致。 */
    private static float normalizeRotation(float r) {
        if (!Float.isFinite(r)) {
            return 0f;
        }
        r = r % 360f;
        if (r > 180f) {
            r -= 360f;
        } else if (r <= -180f) {
            r += 360f;
        }
        return r;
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
        return patch(newText, newFontSize, newVisible, null, null);
    }

    /**
     * 应用用户修改（含位置）：拖拽移动时前端把新的左上角坐标随补丁提交。
     *
     * @param newText     新译文；null 表示不改
     * @param newFontSize 新字号；null 表示不改，且会被抬到不低于 1
     * @param newVisible  是否绘制；null 表示不改
     * @param newX        新的左上角横坐标；null 表示不改
     * @param newY        新的左上角纵坐标；null 表示不改
     * @return 修改后的块
     */
    public EditableBlock patch(String newText, Float newFontSize, Boolean newVisible,
                               Integer newX, Integer newY) {
        return patch(newText, newFontSize, newVisible, newX, newY, null, null);
    }

    /**
     * 应用用户修改（全字段）：位置、颜色、对齐都可在编辑面板里改。
     *
     * @param newText     新译文；null 表示不改
     * @param newFontSize 新字号；null 表示不改，且会被抬到不低于 1
     * @param newVisible  是否绘制；null 表示不改
     * @param newX        新的左上角横坐标；null 表示不改
     * @param newY        新的左上角纵坐标；null 表示不改
     * @param newColorRgb 新前景色 0xRRGGBB；null 表示不改
     * @param newAlign    新对齐 LEFT/CENTER/RIGHT；null/非法表示不改
     * @return 修改后的块
     */
    public EditableBlock patch(String newText, Float newFontSize, Boolean newVisible,
                               Integer newX, Integer newY, Integer newColorRgb, String newAlign) {
        return patch(newText, newFontSize, newVisible, newX, newY,
                null, null, newColorRgb, newAlign, null);
    }

    /**
     * 应用用户修改（含缩放与旋转）：前端缩放手柄按中心等比缩放宽高与字号，
     * 旋转手柄提交绕块中心的角度。
     *
     * @param newText     新译文；null 表示不改
     * @param newFontSize 新字号；null 表示不改，且会被抬到不低于 1
     * @param newVisible  是否绘制；null 表示不改
     * @param newX        新的左上角横坐标；null 表示不改
     * @param newY        新的左上角纵坐标；null 表示不改
     * @param newWidth    新框宽；null 表示不改，传入值会被抬到不低于 4
     * @param newHeight   新框高；null 表示不改，传入值会被抬到不低于 4
     * @param newColorRgb 新前景色 0xRRGGBB；null 表示不改
     * @param newAlign    新对齐 LEFT/CENTER/RIGHT；null/非法表示不改
     * @param newRotation 新旋转角度（度，顺时针为正）；null 表示不改
     * @return 修改后的块
     */
    public EditableBlock patch(String newText, Float newFontSize, Boolean newVisible,
                               Integer newX, Integer newY, Integer newWidth, Integer newHeight,
                               Integer newColorRgb, String newAlign, Float newRotation) {
        float size = newFontSize == null ? fontSize : Math.max(1f, newFontSize);
        // 用户把字号调大时，上限必须跟着抬高，否则重绘会被旧上限压回去
        float cap = newFontSize == null ? capFont : Math.max(capFont, size);
        // 对齐只认合法值，脏数据保持原值，绘制分支不会踩空
        String align = newAlign;
        if (align != null) {
            try {
                align = com.example.demo.model.LineStructure.Alignment
                        .valueOf(align.trim().toUpperCase()).name();
            } catch (IllegalArgumentException e) {
                align = this.align;
            }
        } else {
            align = this.align;
        }
        int color = newColorRgb == null ? colorRgb : (newColorRgb & 0xFFFFFF);
        int w = newWidth == null ? width : Math.max(4, newWidth);
        int h = newHeight == null ? height : Math.max(4, newHeight);
        float rot = newRotation == null ? rotation : newRotation;
        return new EditableBlock(id,
                original,
                newText == null ? text : newText,
                newX == null ? x : newX,
                newY == null ? y : newY,
                w, h,
                size, cap, minFont, maxLines, align, color,
                newVisible == null ? visible : newVisible,
                rot);
    }

    /**
     * 把块的位置钳制回图内：拖拽可能把框拖出画面，越界部分会被拉回来。
     * 规则是整个框保持在图内（框比图还大时贴住左上角），
     * 这样重绘时裁剪分支不会把文字剪得只剩一条缝。
     *
     * @param imgW 图片宽度
     * @param imgH 图片高度
     * @return 位置合法的块（已在图内时原样返回，避免多余的对象分配）
     */
    public EditableBlock clampedTo(int imgW, int imgH) {
        int maxX = Math.max(0, imgW - Math.min(width, imgW));
        int maxY = Math.max(0, imgH - Math.min(height, imgH));
        int cx = Math.max(0, Math.min(x, maxX));
        int cy = Math.max(0, Math.min(y, maxY));
        return cx == x && cy == y ? this
                : new EditableBlock(id, original, text, cx, cy, width, height,
                        fontSize, capFont, minFont, maxLines, align, colorRgb, visible, rotation);
    }

    /** 绘制后把实际字号回写进块，前端输入框据此显示真实值。 */
    public EditableBlock withRenderedFontSize(float actual) {
        float size = actual > 0 ? actual : fontSize;
        return new EditableBlock(id, original, text, x, y, width, height,
                size, Math.max(capFont, size), minFont, maxLines, align, colorRgb, visible,
                rotation);
    }
}
