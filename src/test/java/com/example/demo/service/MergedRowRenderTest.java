package com.example.demo.service;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.LayoutProperties;
import com.example.demo.config.RefineProperties;
import com.example.demo.inpaint.InpaintGate;
import com.example.demo.inpaint.RefinedEraser;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.LayoutPlanner;
import com.example.demo.layout.ScriptDetector;
import com.example.demo.layout.TextBlockBuilder;
import com.example.demo.layout.TextPainter;
import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 合并语义单元的「按行还原」渲染单测（第二批排版优化）。
 *
 * <p>回归目标：多行标题被合并成一个语义单元后，绘制不能按合并框的整体高度
 * 当成一行字（那会画出跨越两行的巨字），必须回到原始每行的框与字号。</p>
 */
class MergedRowRenderTest {

    @Test
    @DisplayName("合并行按原始视觉行绘制：两行各自有译文，没有跨行巨字")
    void mergedRowsPaintPerRow() {
        Rectangle first = new Rectangle(0, 0, 300, 40);
        Rectangle second = new Rectangle(0, 45, 300, 40);
        OcrLine part1 = new OcrLine("2025", first, List.of(first), 0.95f);
        OcrLine part2 = new OcrLine("年度公益证书", second, List.of(second), 0.95f);
        OcrLine merged = new OcrLine("2025 年度公益证书",
                first.union(second), List.of(first, second), 0.95f, List.of(part1, part2));

        BufferedImage source = new BufferedImage(400, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = source.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, source.getWidth(), source.getHeight());
        } finally {
            g.dispose();
        }

        ImageRenderService service = renderService();
        // 短译文最能暴露问题：旧行为会在合并框里画一行 80px 的巨字，直接横穿两行之间的空隙
        BufferedImage result = service.renderDetailed(source, List.of(merged),
                List.of("OK"), "zh-CN").image();

        // 两行各自都要有笔画；旧行为会把整句画成一行，第二行位置不会落字
        assertTrue(darkPixels(result, new Rectangle(0, 0, 300, 40)) > 3,
                "第一行没有绘制译文");
        assertTrue(darkPixels(result, new Rectangle(0, 45, 300, 40)) > 3,
                "第二行没有绘制译文（合并行未按原始行还原）");
        // 两行之间的空隙不能有笔画：有笔画说明还是按合并框画了一行跨行巨字
        assertTrue(darkPixels(result, new Rectangle(0, 41, 300, 4)) < 5,
                "两行之间的空隙被巨字覆盖，说明合并行没有还原成两行");
    }

    /** 统计区域内近黑像素数量。 */
    private int darkPixels(BufferedImage image, Rectangle area) {
        int count = 0;
        for (int y = Math.max(0, area.y); y < Math.min(image.getHeight(), area.y + area.height); y++) {
            for (int x = Math.max(0, area.x); x < Math.min(image.getWidth(), area.x + area.width); x++) {
                int rgb = image.getRGB(x, y) & 0xFFFFFF;
                int gray = ((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF);
                if (gray < 200) {
                    count++;
                }
            }
        }
        return count;
    }

    /** 构造开启 layout.v2 的渲染服务；LaMa 未加载时自动走色块擦除。 */
    private ImageRenderService renderService() {
        LamaProperties lamaProps = new LamaProperties();
        LamaInpaintService lama = new LamaInpaintService(lamaProps);
        InpaintQualityAuditor auditor = new InpaintQualityAuditor();
        RefineProperties refineProps = new RefineProperties();
        refineProps.setEnabled(false);
        RefinedEraser refinedEraser = new RefinedEraser(lama, refineProps);
        InpaintGate gate = new InpaintGate(lama, refinedEraser, refineProps, auditor, lamaProps);
        LayoutProperties layout = new LayoutProperties();
        layout.setV2(true);
        LayoutEngine engine = new LayoutEngine(new TextBlockBuilder(new ScriptDetector()),
                new LayoutPlanner(), new TextPainter(), layout);
        return new ImageRenderService(lama, auditor, gate, lamaProps, engine, layout,
                refinedEraser, refineProps, new ImageDamageDetector());
    }
}
