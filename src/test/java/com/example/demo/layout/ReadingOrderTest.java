package com.example.demo.layout;

import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 阅读顺序排序的单测（第二批排版优化）。
 *
 * <p>覆盖三种版面：双栏正文（必须按栏读）、单栏正文（保持行序）、
 * 表单式标签/取值（栏宽悬殊，必须保持行序）。</p>
 */
class ReadingOrderTest {

    @Test
    @DisplayName("双栏正文：按栏读完左栏再读右栏，而不是逐行左右交错")
    void twoColumnReadsColumnFirst() {
        List<OcrLine> lines = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            int y = i * 60;
            lines.add(line("L" + (i + 1), 0, y, 380, 40));
            lines.add(line("R" + (i + 1), 420, y, 380, 40));
        }
        List<String> texts = texts(ReadingOrder.sort(lines, ReadingOrder.Mode.AUTO));
        assertEquals(List.of("L1", "L2", "L3", "L4", "R1", "R2", "R3", "R4"), texts);
    }

    @Test
    @DisplayName("单栏正文：不存在通栏空白缝，保持先上后下")
    void singleColumnKeepsRowOrder() {
        List<OcrLine> lines = new ArrayList<>();
        lines.add(line("第一行", 10, 0, 780, 40));
        lines.add(line("第二行", 10, 60, 780, 40));
        lines.add(line("第三行", 10, 120, 780, 40));
        List<String> texts = texts(ReadingOrder.sort(lines, ReadingOrder.Mode.AUTO));
        assertEquals(List.of("第一行", "第二行", "第三行"), texts);
    }

    @Test
    @DisplayName("表单式版面：标签列与取值列栏宽悬殊，不误判为双栏")
    void formLayoutStaysRowOrder() {
        List<OcrLine> lines = new ArrayList<>();
        lines.add(line("姓名", 10, 0, 140, 36));
        lines.add(line("张三", 300, 0, 400, 36));
        lines.add(line("性别", 10, 60, 90, 36));
        lines.add(line("男", 300, 60, 470, 36));
        lines.add(line("备注", 10, 120, 120, 36));
        lines.add(line("无", 300, 120, 450, 36));
        List<String> texts = texts(ReadingOrder.sort(lines, ReadingOrder.Mode.AUTO));
        assertEquals(List.of("姓名", "张三", "性别", "男", "备注", "无"), texts);
    }

    @Test
    @DisplayName("强制 columns 模式：即使右缘参差也按栏排序")
    void forcedColumnsIgnoresAlignment() {
        List<OcrLine> lines = new ArrayList<>();
        lines.add(line("L1", 0, 0, 300, 40));
        lines.add(line("R1", 450, 0, 350, 40));
        lines.add(line("L2", 0, 60, 250, 40));
        lines.add(line("R2", 450, 60, 200, 40));
        List<String> texts = texts(ReadingOrder.sort(lines, ReadingOrder.Mode.COLUMNS));
        assertEquals(List.of("L1", "L2", "R1", "R2"), texts);
    }

    @Test
    @DisplayName("rows 模式与旧行为一致：先 y 后 x")
    void rowsModeMatchesLegacyOrder() {
        List<OcrLine> lines = new ArrayList<>();
        lines.add(line("R1", 420, 0, 380, 40));
        lines.add(line("L1", 0, 0, 380, 40));
        lines.add(line("L2", 0, 60, 380, 40));
        List<String> texts = texts(ReadingOrder.sort(lines, ReadingOrder.Mode.ROWS));
        assertEquals(List.of("L1", "R1", "L2"), texts);
    }

    @Test
    @DisplayName("通栏标题 + 双栏正文：标题先读，再按栏读，不被标题填满栏缝")
    void fullWidthTitleDoesNotBreakColumns() {
        List<OcrLine> lines = new ArrayList<>();
        lines.add(line("标题", 0, 0, 800, 40));
        for (int i = 0; i < 4; i++) {
            int y = 80 + i * 60;
            lines.add(line("L" + (i + 1), 0, y, 380, 40));
            lines.add(line("R" + (i + 1), 420, y, 380, 40));
        }
        List<String> texts = texts(ReadingOrder.sort(lines, ReadingOrder.Mode.AUTO));
        assertEquals(List.of("标题", "L1", "L2", "L3", "L4", "R1", "R2", "R3", "R4"), texts);
    }

    @Test
    @DisplayName("表格版面：即便行列对齐也不按栏读，保持单元格行序")
    void tableKeepsRowOrder() {
        List<OcrLine> lines = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            int y = r * 50;
            lines.add(line("L" + r, 100, y, 120, 30));
            lines.add(line("R" + r, 400, y, 150, 30));
        }
        List<TableGrid> tables = new StructureAnalyzer().analyze(lines).tables();

        List<String> texts = texts(ReadingOrder.sort(lines, ReadingOrder.Mode.AUTO, tables));
        assertEquals(List.of("L0", "R0", "L1", "R1", "L2", "R2"), texts);
    }

    private static OcrLine line(String text, int x, int y, int width, int height) {
        Rectangle box = new Rectangle(x, y, width, height);
        return new OcrLine(text, box, List.of(box), 0.9f);
    }

    private static List<String> texts(List<OcrLine> lines) {
        List<String> out = new ArrayList<>(lines.size());
        for (OcrLine line : lines) {
            out.add(line.getText());
        }
        return out;
    }
}
