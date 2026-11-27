package com.example.demo.service;

import com.example.demo.config.LayoutProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.LayoutPlanner;
import com.example.demo.layout.ScriptDetector;
import com.example.demo.layout.StructureAnalyzer;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 结构标注接入整理器后的回归：段落行不合并、表格单字单元格不被当噪声丢弃。 */
class OcrStructureRefinerTest {

    private PpOcrProperties properties;
    private BufferedImage blank;

    @BeforeEach
    void setUp() {
        properties = new PpOcrProperties();
        properties.setMinBoxGradient(0);
        properties.setRecMinScore(0f);
        blank = new BufferedImage(900, 400, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = blank.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, blank.getWidth(), blank.getHeight());
        } finally {
            g.dispose();
        }
    }

    @Test
    @DisplayName("正文段落：四行紧邻正文保持四行，不再被合并成一行巨字")
    void paragraphLinesStaySeparate() {
        List<OcrLine> raw = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            raw.add(line("正文第" + (i + 1) + "行", 100, i * 35, 600, 30, 0.95f));
        }

        List<OcrLine> refined = refiner(new LayoutProperties()).refine(raw, blank);

        assertEquals(4, refined.size(), "段落行必须保持独立，避免合并后按块高画成巨字");
        for (OcrLine line : refined) {
            assertTrue(line.getStructure().inParagraph());
        }
    }

    @Test
    @DisplayName("表格：单字单元格不被噪声过滤，且不跨列合并")
    void tableSingleCharCellsSurvive() {
        List<OcrLine> raw = List.of(
                line("是", 100, 0, 40, 30, 0.6f),
                line("否", 300, 0, 40, 30, 0.6f),
                line("是", 100, 50, 40, 30, 0.6f),
                line("否", 300, 50, 40, 30, 0.6f));

        List<OcrLine> refined = refiner(new LayoutProperties()).refine(raw, blank);

        assertEquals(4, refined.size(), "表格单元格应各成一行，不能被丢弃或合并");
        for (OcrLine line : refined) {
            assertTrue(line.getStructure().inTable());
        }
    }

    @Test
    @DisplayName("合并上限：五行紧邻文本不会全部卷进一个语义单元")
    void mergeMaxPartsLimitsBlock() {
        LayoutProperties layout = new LayoutProperties();
        layout.setStructureEnabled(false);   // 排除段落规则，只考察合并上限
        layout.setMergeMaxParts(4);
        List<OcrLine> raw = new ArrayList<>();
        // 同一视觉行的 5 个碎框：合并后框高不增长，能单独考察 parts 上限
        for (int i = 0; i < 5; i++) {
            raw.add(line("Line" + i, 100 + i * 105, 0, 100, 30, 0.95f));
        }

        // 五行英文行大小写规则不会先被合并；这里只断言结果不会是 1 个 5-part 单元
        List<OcrLine> refined = refiner(layout).refine(raw, blank);
        int maxParts = refined.stream().mapToInt(l -> Math.max(1, l.getParts().size())).max().orElse(0);
        assertTrue(refined.size() >= 2 || maxParts <= 4,
                "合并单元不得超过 4 个原始行");

        LayoutProperties unlimited = new LayoutProperties();
        unlimited.setStructureEnabled(false);
        unlimited.setMergeMaxParts(8);
        List<OcrLine> merged = refiner(unlimited).refine(raw, blank);
        assertTrue(merged.stream().anyMatch(l -> l.getParts().size() == 5),
                "提高上限后应能合并成 5 行单元");
    }

    @Test
    @DisplayName("结构开关关闭时恢复第二批行为：正文行会被合并")
    void structureDisabledRestoresLegacyMerge() {
        LayoutProperties layout = new LayoutProperties();
        layout.setStructureEnabled(false);

        List<OcrLine> raw = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            raw.add(line("正文第" + (i + 1) + "行", 100, i * 35, 600, 30, 0.95f));
        }

        assertEquals(1, refiner(layout).refine(raw, blank).size());
    }

    private OcrResultRefiner refiner(LayoutProperties layout) {
        ScriptDetector detector = new ScriptDetector();
        TextBlockBuilder builder = new TextBlockBuilder(detector);
        LayoutEngine engine = new LayoutEngine(builder, new LayoutPlanner(layout), new TextPainter(), layout);
        return new OcrResultRefiner(properties, engine, layout, new StructureAnalyzer(layout));
    }

    private static OcrLine line(String text, int x, int y, int width, int height, float confidence) {
        Rectangle box = new Rectangle(x, y, width, height);
        return new OcrLine(text, box, List.of(box), confidence);
    }
}
