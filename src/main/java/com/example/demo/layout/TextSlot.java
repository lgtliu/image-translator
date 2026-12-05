package com.example.demo.layout;

import com.example.demo.model.LineStructure;

import java.awt.Rectangle;
import java.awt.geom.AffineTransform;

/**
 * 一行译文的绘制槽位（方案 3.3 / S6，第三批增加对齐锚点；P1-2 增加旋转元数据）。
 *
 * @param bounds    目标绘制框（原图坐标）
 * @param capFont   字号上限 = min(行高×1.05, 块最大字形×1.15)
 * @param minFont   字号下限（LABEL 9px，其余 8px）
 * @param maxLines  行数上限 = floor(块高 / (字号×1.25))，至少 1
 * @param alignment 对齐方式：译文变短时仍锚在原来的右侧/中间
 * @param rotation  绘制角度（度）。P1-2 只对孤立竖排标签自动设为 -90；
 *                  元数据由调用方施加 {@link AffineTransform}，TextPainter 本身不旋转。
 */
public record TextSlot(Rectangle bounds, float capFont, float minFont, int maxLines,
                       LineStructure.Alignment alignment, float rotation) {

    /** 旧构造器：默认左对齐、不旋转，保持既有调用方行为不变。 */
    public TextSlot(Rectangle bounds, float capFont, float minFont, int maxLines) {
        this(bounds, capFont, minFont, maxLines, LineStructure.Alignment.LEFT, 0f);
    }

    /** 保留第三批 5 参构造器。 */
    public TextSlot(Rectangle bounds, float capFont, float minFont, int maxLines,
                    LineStructure.Alignment alignment) {
        this(bounds, capFont, minFont, maxLines, alignment, 0f);
    }

    /** 槽位内边距后的可用宽度（左右各留 3px）。 */
    public int width() {
        return Math.max(4, bounds.width - 6);
    }

    /** 是否是需要旋转绘制的竖排槽位。 */
    public boolean vertical() {
        return Math.abs(rotation) > 45f;
    }

    /**
     * 旋转绘制时使用的本地坐标框：保持中心不变、宽高互换。
     *
     * <p>竖排标签的原图框是「高而窄」；旋转 -90° 后，绘制坐标系里的可用宽度
     * 应等于原框高度，否则 `FRONT / DETAIL` 会被按窄边压到 8px 以下。
     * 非 ±90° 的手动旋转保持原框，兼容既有编辑重绘行为。</p>
     */
    public Rectangle paintBounds() {
        if (!vertical()) {
            return bounds;
        }
        int cx = bounds.x + bounds.width / 2;
        int cy = bounds.y + bounds.height / 2;
        return new Rectangle(cx - bounds.height / 2, cy - bounds.width / 2,
                bounds.height, bounds.width);
    }

    /** 复制槽位并替换 bounds，保留旋转等元数据。 */
    public TextSlot withBounds(Rectangle newBounds) {
        return new TextSlot(newBounds, capFont, minFont, maxLines, alignment, rotation);
    }
}
