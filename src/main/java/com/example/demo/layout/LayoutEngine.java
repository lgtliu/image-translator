package com.example.demo.layout;

import com.example.demo.config.LayoutProperties;
import com.example.demo.model.OcrLine;
import org.springframework.stereotype.Component;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.List;

/**
 * 版面引擎门面（方案阶段2）：把块分组、槽位规划与槽位绘制收口成一个入口，
 * 并持有 layout.v2 开关。渲染服务只与本类交互。
 */
@Component
public class LayoutEngine {

    /** 块与其覆盖的行索引（行索引对齐渲染循环）。 */
    public record BlockGroup(OcrBlock block, List<Integer> lineIndexes) {
    }

    private final TextBlockBuilder builder;
    private final LayoutPlanner planner;
    private final TextPainter painter;
    private final LayoutProperties properties;

    public LayoutEngine(TextBlockBuilder builder, LayoutPlanner planner,
                        TextPainter painter, LayoutProperties properties) {
        this.builder = builder;
        this.planner = planner;
        this.painter = painter;
        this.properties = properties;
    }

    /** @return layout.v2 是否开启 */
    public boolean enabled() {
        return properties.isV2();
    }

    /** 把行分组为语义块，并记录每行在原列表中的索引。 */
    public List<BlockGroup> group(List<OcrLine> lines, int imageHeight) {
        List<OcrBlock> blocks = builder.build(lines, imageHeight);
        List<BlockGroup> groups = new java.util.ArrayList<>();
        int cursor = 0;
        for (OcrBlock block : blocks) {
            List<Integer> indexes = new java.util.ArrayList<>();
            for (int k = 0; k < block.rows().size(); k++) {
                indexes.add(cursor++);
            }
            groups.add(new BlockGroup(block, indexes));
        }
        return groups;
    }

    /** 图标噪声过滤（P0-05）。 */
    public boolean isIconNoise(OcrLine line, Rectangle imageBounds) {
        return builder.isIconNoise(line, imageBounds);
    }

    /** 为单行规划槽位（字号受原行高与块字形上限双重约束）。 */
    public TextSlot slot(OcrRow row, OcrBlock block, Rectangle imageBounds) {
        return planner.planSlot(row, block, imageBounds);
    }

    /** 按槽位绘制译文，返回实际字号。 */
    public float paint(Graphics2D g, String text, TextSlot slot, Color fg, Font base) {
        return painter.paint(g, text, slot, fg, base);
    }

    /** P1-3：绘制并返回真实溢出状态，供渲染端生成 render:overflow 告警。 */
    public TextPainter.PaintResult paintDetailed(Graphics2D g, String text, TextSlot slot,
                                                 Color fg, Font base) {
        return painter.paintDetailed(g, text, slot, fg, base);
    }

    /** P1-2：竖排标签纵向扩展（调用方负责遮挡与背景同色检查）。 */
    public Rectangle expandVertical(Rectangle bounds) {
        return planner.expandVerticalBounds(bounds);
    }
}
