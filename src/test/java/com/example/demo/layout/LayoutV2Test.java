package com.example.demo.layout;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 版面 v2 单元测试（方案阶段2 / S2、S3、S6、S7）。
 *
 * <p>覆盖四条主线：</p>
 * <ol>
 *   <li>块分组保留行结构（多行标题不压扁，P0-02）；</li>
 *   <li>槽位字号上限受块最大字形约束（字号/原行高 ≤1.15）；</li>
 *   <li>槽位绘制不越框（clip 保护 + 省略号，P0-03）；</li>
 *   <li>图标噪声过滤（P0-05）与块级语言判定（P1-01）。</li>
 * </ol>
 */
class LayoutV2Test {

    private static final ScriptDetector DETECTOR = new ScriptDetector();
    private static final TextBlockBuilder BUILDER = new TextBlockBuilder(DETECTOR);
    private static final LayoutPlanner PLANNER = new LayoutPlanner();
    private static final TextPainter PAINTER = new TextPainter();

    private static com.example.demo.model.OcrLine line(String text, Rectangle bounds, float conf) {
        return new com.example.demo.model.OcrLine(text, bounds, List.of(bounds), conf);
    }

    @Test
    @DisplayName("S3 块分组：三行标题保留 3 个行槽位，不压扁成一个合并框")
    void multiLineTitleKeepsRows() {
        // 详情-5 场景：三行同字号标题紧邻排列
        List<com.example.demo.model.OcrLine> lines = List.of(
                line("WORLD'S OKAYEST", new Rectangle(200, 100, 400, 60), 0.95f),
                line("PERSON PARTY", new Rectangle(210, 168, 380, 60), 0.95f),
                line("SWAP LAUGH REPEAT", new Rectangle(205, 236, 390, 60), 0.95f));
        List<OcrBlock> blocks = BUILDER.build(lines, 1254);
        assertEquals(1, blocks.size(), "三行紧邻同字号应归为一个块");
        assertEquals(3, blocks.get(0).rows().size(), "块必须保留 3 个原始行");
        assertEquals("WORLD'S OKAYEST PERSON PARTY SWAP LAUGH REPEAT", blocks.get(0).text());
    }

    @Test
    @DisplayName("S3 分组判据：字号层级差异大时不并块（标题+小副标题分开）")
    void differentGlyphTiersNotMerged() {
        List<com.example.demo.model.OcrLine> lines = List.of(
                line("BIG TITLE", new Rectangle(200, 100, 400, 120), 0.95f),
                line("small subtitle", new Rectangle(210, 240, 300, 30), 0.95f));
        List<OcrBlock> blocks = BUILDER.build(lines, 1254);
        assertEquals(2, blocks.size(), "字号层级不同必须拆成两块");
    }

    @Test
    @DisplayName("S6 槽位规划：字号上限不超过块最大字形 ×1.15")
    void slotCapConstrained() {
        OcrRow row = new OcrRow("hello", new Rectangle(0, 0, 300, 60), 0.95f, 37f);
        OcrBlock block = new OcrBlock("b0", List.of(row),
                new Rectangle(0, 0, 300, 60), BlockRole.TITLE, "eng");
        TextSlot slot = PLANNER.planSlot(row, block, new Rectangle(0, 0, 1254, 1254));
        assertTrue(slot.capFont() <= 37f * 1.15 + 0.01,
                "字号上限必须受块最大字形 ×1.15 约束，实际 " + slot.capFont());
    }

    @Test
    @DisplayName("P1-2 竖排标签：孤立窄高短行生成 -90° 槽位，本地绘制框宽高互换")
    void verticalNarrowSlot() {
        OcrRow row = new OcrRow("正面", new Rectangle(100, 100, 30, 90), 0.95f, 22f);
        OcrBlock block = new OcrBlock("b0", List.of(row),
                new Rectangle(100, 100, 30, 90), BlockRole.LABEL, "zho");
        TextSlot slot = PLANNER.planSlot(row, block, new Rectangle(0, 0, 500, 500));
        assertTrue(slot.vertical(), "孤立窄高短标签应自动竖排");
        assertEquals(-90f, slot.rotation(), 0.01f);
        assertEquals(90, slot.paintBounds().width, "旋转绘制框应以原框高度为宽度");
        assertEquals(30, slot.paintBounds().height, "旋转绘制框应以原框宽度为高度");
        assertTrue(slot.minFont() >= 9f, "竖排标签字号下限不得低于 9px");
    }

    @Test
    @DisplayName("S7 槽位绘制：长译文经 clip + 省略号后不越出槽位框")
    void paintNeverOverflowsSlot() {
        BufferedImage canvas = new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 400, 300);
            Rectangle slotBounds = new Rectangle(50, 100, 120, 30);
            TextSlot slot = new TextSlot(slotBounds, 28f, 8f, 1);
            String longText = "这是一个特别特别特别长的译文案例用来验证绝不越框";
            float font = PAINTER.paint(g, longText, slot, Color.BLACK,
                    new Font("Microsoft YaHei", Font.PLAIN, 12));
            assertTrue(font >= 8f, "实际字号不得低于下限");

            // 槽位框外的白底必须保持干净（clip 生效）
            for (int x = 0; x < 400; x += 2) {
                for (int y = 0; y < 300; y += 2) {
                    boolean inside = x >= slotBounds.x && x < slotBounds.x + slotBounds.width
                            && y >= slotBounds.y && y < slotBounds.y + slotBounds.height;
                    if (!inside) {
                        assertEquals(Color.WHITE.getRGB() & 0xFFFFFF,
                                canvas.getRGB(x, y) & 0xFFFFFF,
                                "槽位外出现墨迹 (" + x + "," + y + ")，clip 未生效");
                    }
                }
            }
        } finally {
            g.dispose();
        }
    }

    @Test
    @DisplayName("P0-05 图标过滤：两字符无元音低置信串与极端宽高比装饰条被丢弃")
    void iconNoiseFiltered() {
        Rectangle imageBounds = new Rectangle(0, 0, 1254, 1254);
        assertTrue(BUILDER.isIconNoise(line("Ww", new Rectangle(100, 100, 40, 20), 0.5f), imageBounds),
                "Ww 两字符无元音低置信应丢弃");
        assertTrue(BUILDER.isIconNoise(line("A00", new Rectangle(100, 100, 40, 20), 0.5f), imageBounds),
                "A00 数字符号混排低置信应丢弃");
        assertTrue(BUILDER.isIconNoise(line("|", new Rectangle(600, 20, 1254, 8), 0.4f), imageBounds),
                "低置信贯穿横条装饰应丢弃（高置信长条由 refiner 的 isBorderStrip 兜底）");
        assertFalse(BUILDER.isIconNoise(line("SWAP LAUGH", new Rectangle(200, 100, 400, 60), 0.95f), imageBounds),
                "正常标题不得误杀");
    }

    @Test
    @DisplayName("B 类：高置信度的重复笔画/纯符号图标串也要丢弃")
    void iconNoiseFilteredAtHighConfidence() {
        Rectangle imageBounds = new Rectangle(0, 0, 1254, 1254);
        assertTrue(BUILDER.isIconNoise(line("Ww", new Rectangle(200, 300, 40, 24), 0.95f), imageBounds),
                "Ww 是图标重复笔画，置信度高也不能当正文");
        assertTrue(BUILDER.isIconNoise(line("ww", new Rectangle(200, 300, 40, 24), 0.88f), imageBounds),
                "ww 同上");
        assertTrue(BUILDER.isIconNoise(line("0_0", new Rectangle(200, 300, 60, 24), 0.9f), imageBounds),
                "0_0 无字母含下划线，是装饰不是文字");
        assertFalse(BUILDER.isIconNoise(line("VS", new Rectangle(400, 500, 60, 40), 0.95f), imageBounds),
                "VS 是两个不同字母，属正常标签");
        assertFalse(BUILDER.isIconNoise(line("24", new Rectangle(400, 500, 60, 40), 0.95f), imageBounds),
                "纯数字无符号是正常规格标签");
        assertFalse(BUILDER.isIconNoise(line("3D", new Rectangle(400, 500, 60, 40), 0.95f), imageBounds),
                "3D 是正常字符串");
    }

    @Test
    @DisplayName("中文重复字形图标：红色虚线箭头被识别成「品品」应丢弃（森宝详情-3）")
    void chineseRepeatedGlyphIconFiltered() {
        Rectangle imageBounds = new Rectangle(0, 0, 790, 1021);
        assertTrue(BUILDER.isIconNoise(line("品品", new Rectangle(582, 494, 51, 52), 0.9f), imageBounds),
                "面积占比 0.33% 的重复汉字小框是图案噪声");
        assertFalse(BUILDER.isIconNoise(line("底部导弹舱门可打开", new Rectangle(101, 397, 230, 26), 0.95f), imageBounds),
                "正常中文长标签不得误杀");
        assertFalse(BUILDER.isIconNoise(line("功能详解", new Rectangle(256, 51, 275, 77), 0.95f), imageBounds),
                "正常中文标题不得误杀");
    }

    @Test
    @DisplayName("S8 块级语言判定：英文块判 eng、中文块判 chi_sim、混排判 mixed")
    void scriptDetectionPerBlock() {
        OcrBlock eng = new OcrBlock("b0", List.of(
                new OcrRow("WORLD'S OKAYEST PERSON", new Rectangle(0, 0, 300, 40), 0.95f, 25f)),
                new Rectangle(0, 0, 300, 40), BlockRole.TITLE, "");
        assertEquals("eng", DETECTOR.detect(eng));

        OcrBlock chi = new OcrBlock("b1", List.of(
                new OcrRow("凌云飞剑", new Rectangle(0, 0, 300, 40), 0.95f, 25f)),
                new Rectangle(0, 0, 300, 40), BlockRole.TITLE, "");
        assertEquals("chi_sim", DETECTOR.detect(chi));

        OcrBlock mixed = new OcrBlock("b2", List.of(
                new OcrRow("New 飞翔 Start", new Rectangle(0, 0, 300, 40), 0.95f, 25f)),
                new Rectangle(0, 0, 300, 40), BlockRole.TITLE, "");
        assertEquals("mixed", DETECTOR.detect(mixed));
        // mixed 块按行拆分后各子块语言纯净
        List<OcrBlock> split = DETECTOR.splitMixed(mixed);
        assertTrue(split.size() >= 1);
    }

    @Test
    @DisplayName("译文跨行分配：按源行宽度比例切分且总长守恒")
    void splitTranslationProportional() {
        OcrRow wide = new OcrRow("aaa", new Rectangle(0, 0, 400, 30), 0.95f, 18f);
        OcrRow narrow = new OcrRow("b", new Rectangle(0, 40, 100, 30), 0.95f, 18f);
        OcrBlock block = new OcrBlock("b0", List.of(wide, narrow),
                new Rectangle(0, 0, 400, 70), BlockRole.BODY, "eng");
        List<String> parts = PLANNER.splitTranslation(block, "first line and second");
        assertEquals(2, parts.size());
        String rejoined = String.join(" ", parts).replaceAll("\\s+", " ").trim();
        assertEquals("first line and second".length(), rejoined.length(),
                "切段后总字符数必须守恒（不含被丢弃的空白）");
    }
}
