package com.example.demo.layout;

import com.example.demo.model.LineStructure;

import java.awt.Rectangle;

/**
 * 一行译文的绘制槽位（方案 3.3 / S6，第三批增加对齐锚点）。
 *
 * @param bounds   目标绘制框（原图坐标）
 * @param capFont  字号上限 = min(行高×1.05, 块最大字形×1.15)
 * @param minFont  字号下限（LABEL 9px，其余 8px）
 * @param maxLines 行数上限 = floor(块高 / (字号×1.25))，至少 1
 * @param alignment 对齐方式：译文变短时仍锚在原来的右侧/中间
 */
public record TextSlot(Rectangle bounds, float capFont, float minFont, int maxLines,
                       LineStructure.Alignment alignment) {

    /** 旧构造器：默认左对齐，保持既有调用方行为不变。 */
    public TextSlot(Rectangle bounds, float capFont, float minFont, int maxLines) {
        this(bounds, capFont, minFont, maxLines, LineStructure.Alignment.LEFT);
    }

    /** 槽位内边距后的可用宽度（左右各留 3px）。 */
    public int width() {
        return Math.max(4, bounds.width - 6);
    }
}
