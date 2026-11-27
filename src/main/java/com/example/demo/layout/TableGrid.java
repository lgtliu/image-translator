package com.example.demo.layout;

import java.awt.Rectangle;
import java.util.List;

/**
 * 几何推断出的表格网格（第三批排版优化）。
 *
 * <p>不依赖表格线（很多表格只有对齐的文字、没有可见边框）：把行按 y 聚类、
 * 把单元格按 x 聚类，若至少两行都有两个以上落在同一组列带里的短单元格，
 * 就认为这是一张表格。这样每个单元格可以独立翻译、独立绘制，不会被
 * 「同一视觉行合并」逻辑拼成一串。</p>
 *
 * @param id           表格编号
 * @param bounds       表格外接框
 * @param columnRanges 各列的 [left, right) 横向范围
 * @param rowBands     各行的 y 范围（矩形只有 y/height 有效）
 */
public record TableGrid(int id, Rectangle bounds, List<int[]> columnRanges,
                        List<Rectangle> rowBands) {

    /** 矩形中心是否位于该表格范围内。 */
    public boolean contains(Rectangle box) {
        return box != null && bounds.contains(box.getCenterX(), box.getCenterY());
    }

    /** 行号；不在任何行带内返回 -1。 */
    public int rowOf(Rectangle box) {
        if (box == null) {
            return -1;
        }
        double centerY = box.getCenterY();
        for (int i = 0; i < rowBands.size(); i++) {
            Rectangle band = rowBands.get(i);
            if (centerY >= band.y && centerY < band.y + band.height) {
                return i;
            }
        }
        return -1;
    }

    /** 列号；按中心点落在哪一列，越界时取最近的一列。 */
    public int columnOf(Rectangle box) {
        if (box == null || columnRanges.isEmpty()) {
            return -1;
        }
        double center = box.getCenterX();
        int best = 0;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i < columnRanges.size(); i++) {
            int[] range = columnRanges.get(i);
            if (center >= range[0] && center < range[1]) {
                return i;
            }
            double distance = center < range[0] ? range[0] - center : center - range[1];
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return best;
    }
}
