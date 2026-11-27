package com.example.demo.service;

import com.example.demo.config.LayoutProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.LayoutPlanner;
import com.example.demo.layout.ScriptDetector;
import com.example.demo.layout.TextBlockBuilder;
import com.example.demo.layout.TextPainter;
import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 整理器的排版行为单测（第二批排版优化）：
 * 合并只服务翻译上下文、原始行必须保留；auto 模式下双栏按栏读。
 */
class OcrRefinerLayoutTest {

    private PpOcrProperties properties;
    private BufferedImage blank;

    @BeforeEach
    void setUp() {
        properties = new PpOcrProperties();
        // 单测不校验笔画能量，也不需要置信度门槛
        properties.setMinBoxGradient(0);
        properties.setRecMinScore(0f);
        blank = new BufferedImage(900, 320, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = blank.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, blank.getWidth(), blank.getHeight());
        } finally {
            g.dispose();
        }
    }

    @Test
    @DisplayName("多行标题合并后仍保留原始行（渲染按行还原框与字号）")
    void mergeKeepsOriginalRows() {
        OcrResultRefiner refiner = refiner(new LayoutProperties());
        List<OcrLine> raw = List.of(
                line("White", 100, 0, 300, 40),
                line("Elephant", 100, 45, 300, 40));

        List<OcrLine> refined = refiner.refine(raw, blank);

        assertEquals(1, refined.size(), "相邻两行应合并为一个语义单元，供翻译使用");
        assertEquals("White Elephant", refined.get(0).getText());
        assertNotNull(refined.get(0).getParts());
        assertEquals(2, refined.get(0).getParts().size(), "合并前的原始行必须保留");
        assertEquals(new Rectangle(100, 0, 300, 40), refined.get(0).getParts().get(0).getBounds());
        assertEquals(new Rectangle(100, 45, 300, 40), refined.get(0).getParts().get(1).getBounds());
    }

    @Test
    @DisplayName("auto 阅读顺序：双栏内容按栏读，而非逐行交错")
    void autoReadingOrderReadsByColumn() {
        LayoutProperties layout = new LayoutProperties();
        layout.setReadingOrder("auto");
        OcrResultRefiner refiner = refiner(layout);

        List<OcrLine> raw = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            int y = i * 60;
            raw.add(line("L" + (i + 1), 0, y, 380, 40));
            raw.add(line("R" + (i + 1), 420, y, 380, 40));
        }

        List<String> texts = new ArrayList<>();
        for (OcrLine line : refiner.refine(raw, blank)) {
            texts.add(line.getText());
        }

        assertEquals(List.of("L1", "L2", "L3", "L4", "R1", "R2", "R3", "R4"), texts);
    }

    @Test
    @DisplayName("rows 阅读顺序保持旧行为")
    void rowsReadingOrderKeepsLegacyOrder() {
        OcrResultRefiner refiner = refiner(new LayoutProperties());
        List<OcrLine> raw = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int y = i * 60;
            raw.add(line("R" + (i + 1), 420, y, 380, 40));
            raw.add(line("L" + (i + 1), 0, y, 380, 40));
        }
        List<String> texts = new ArrayList<>();
        for (OcrLine line : refiner.refine(raw, blank)) {
            texts.add(line.getText());
        }
        assertEquals(List.of("L1", "R1", "L2", "R2", "L3", "R3"), texts);
    }

    private OcrResultRefiner refiner(LayoutProperties layout) {
        ScriptDetector detector = new ScriptDetector();
        TextBlockBuilder builder = new TextBlockBuilder(detector);
        LayoutEngine engine = new LayoutEngine(builder, new LayoutPlanner(), new TextPainter(), layout);
        return new OcrResultRefiner(properties, engine, layout);
    }

    private static OcrLine line(String text, int x, int y, int width, int height) {
        Rectangle box = new Rectangle(x, y, width, height);
        return new OcrLine(text, box, List.of(box), 0.9f);
    }
}
