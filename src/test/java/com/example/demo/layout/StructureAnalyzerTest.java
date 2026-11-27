package com.example.demo.layout;

import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 版面结构分析（第三批）单测：段落、表格单元格与对齐标注。 */
class StructureAnalyzerTest {

    private final StructureAnalyzer analyzer = new StructureAnalyzer();

    @Test
    @DisplayName("正文段落：连续齐头紧邻行标为同一段落，保留逐行换行")
    void marksParagraphLines() {
        List<OcrLine> lines = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            lines.add(line("正文第" + (i + 1) + "行", 100, i * 35, 600, 30));
        }

        List<OcrLine> out = analyzer.analyze(lines).lines();

        assertEquals(4, out.size());
        for (OcrLine line : out) {
            assertTrue(line.getStructure().inParagraph(), "正文行应被标为段落行");
            assertEquals(0, line.getStructure().paragraphId());
        }
        assertEquals(List.of(0, 1, 2, 3),
                out.stream().map(line -> line.getStructure().lineInParagraph()).toList());
    }

    @Test
    @DisplayName("两行标题不应被误判为段落（保持第二批的合并行为）")
    void twoLineTitleIsNotParagraph() {
        List<OcrLine> lines = List.of(
                line("White", 100, 0, 300, 40),
                line("Elephant", 100, 45, 300, 40));

        List<OcrLine> out = analyzer.analyze(lines).lines();

        for (OcrLine line : out) {
            assertFalse(line.getStructure().inParagraph());
        }
    }

    @Test
    @DisplayName("开关开启后，大字号多行标题也标为段落（逐行独立翻译）")
    void includeTitlesAsParagraphs() {
        StructureAnalyzer withTitles = new StructureAnalyzer(true, 3, true, 2, true);
        List<OcrLine> title = List.of(
                line("Never-Ending", 27, 48, 556, 103),
                line("Middle Finger", 22, 126, 694, 136),
                line("Prank Gift Box", 29, 233, 692, 111));

        List<OcrLine> out = withTitles.analyze(title).lines();

        for (OcrLine line : out) {
            assertTrue(line.getStructure().inParagraph(), "开关开启后标题行也应逐行独立");
        }
    }

    @Test
    @DisplayName("无边框表格：按行列聚类，给每个单元格标注行列号")
    void detectsTableGridAndCells() {
        List<OcrLine> lines = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            int y = r * 50;
            lines.add(line("L" + r, 100, y, 120, 30));
            lines.add(line("R" + r, 400, y, 150, 30));
        }

        StructureAnalyzer.StructureResult result = analyzer.analyze(lines);

        assertEquals(1, result.tables().size(), "三行两列应对齐成一张表格");
        assertEquals(1.0, result.tableLineRatio(lines), 0.001);
        for (OcrLine line : result.lines()) {
            assertTrue(line.getStructure().inTable());
            assertTrue(line.getStructure().tableCol() >= 0);
            assertTrue(line.getStructure().tableRow() >= 0);
        }
        assertEquals(0, result.lines().get(0).getStructure().tableCol());
        assertEquals(1, result.lines().get(1).getStructure().tableCol());
    }

    @Test
    @DisplayName("满格表格：单元格占满列带、没有横向间隙时也能识别")
    void detectsFullGridTableWithoutShortCells() {
        List<OcrLine> lines = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            int y = r * 85;
            lines.add(line("L" + r, 100, y, 180, 40));
            lines.add(line("R" + r, 300, y, 150, 40));
        }

        StructureAnalyzer.StructureResult result = analyzer.analyze(lines);

        assertEquals(1, result.tables().size(), "满格三行表格应被识别");
        for (OcrLine line : result.lines()) {
            assertTrue(line.getStructure().inTable());
        }
    }

    @Test
    @DisplayName("2 行满格表格：表头 + 数值行，单元格占满列带也能识别")
    void detectsTwoRowFullGridTable() {
        List<OcrLine> lines = List.of(
                line("Product", 100, 0, 180, 40),
                line("Price", 300, 0, 150, 40),
                line("Nested Box Toy", 100, 90, 180, 40),
                line("$19.99", 300, 90, 150, 40));

        StructureAnalyzer.StructureResult result = analyzer.analyze(lines);

        assertEquals(1, result.tables().size(), "两行满格表格应被识别");
        for (OcrLine line : result.lines()) {
            assertTrue(line.getStructure().inTable());
        }
    }

    @Test
    @DisplayName("2 行双栏正文：行距紧凑，即使首行很短也不判为表格")
    void twoRowTwoColumnTextIsNotTable() {
        List<OcrLine> lines = List.of(
                line("Hello world", 0, 0, 380, 40),
                line("Another line", 420, 0, 380, 40),
                line("Third line", 0, 40, 380, 40),
                line("Fourth line", 420, 40, 380, 40));

        assertTrue(analyzer.analyze(lines).tables().isEmpty(),
                "行距紧凑的两行双栏正文不得判为表格");
    }

    @Test
    @DisplayName("双栏正文不得被误判为表格（单元格宽度应明显窄于列带）")
    void twoColumnTextIsNotTable() {
        List<OcrLine> lines = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            int y = i * 60;
            lines.add(line("左栏" + i, 0, y, 380, 40));
            lines.add(line("右栏" + i, 420, y, 380, 40));
        }

        assertTrue(analyzer.analyze(lines).tables().isEmpty());
    }

    @Test
    @DisplayName("结构开关关闭时退回第二批行为")
    void disabledAnalyzerKeepsInput() {
        StructureAnalyzer disabled = new StructureAnalyzer(false, 3, true, 2, false);
        List<OcrLine> lines = List.of(line("A", 0, 0, 100, 30), line("B", 0, 40, 100, 30));
        StructureAnalyzer.StructureResult result = disabled.analyze(lines);

        assertTrue(result.tables().isEmpty());
        for (OcrLine line : result.lines()) {
            assertFalse(line.getStructure().inParagraph());
        }
    }

    private static OcrLine line(String text, int x, int y, int width, int height) {
        Rectangle box = new Rectangle(x, y, width, height);
        return new OcrLine(text, box, List.of(box), 0.9f);
    }
}
