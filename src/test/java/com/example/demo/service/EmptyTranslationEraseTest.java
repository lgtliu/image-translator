package com.example.demo.service;

import com.example.demo.inpaint.InpaintGate;
import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 空译文中文行必须仍进入擦除列表（2026-11-28，森宝详情-15）。
 *
 * <p>中译英时模型原样吐回中文，validator 置空译文；若 expandRows 因译文为空
 * 直接丢掉该行，中文原文就原样留在底图。修复后空译文的中文行仍保留一个
 * RenderRow（空译文），确保进入 eraseLines，绘制阶段自然跳过。</p>
 */
class EmptyTranslationEraseTest {

    @SuppressWarnings("unchecked")
    private List<?> expandRows(List<OcrLine> lines, List<String> translations) throws Exception {
        ImageRenderService svc = new ImageRenderService(
                mock(LamaInpaintService.class), mock(InpaintQualityAuditor.class),
                mock(InpaintGate.class), mock(com.example.demo.config.LamaProperties.class),
                mock(com.example.demo.layout.LayoutEngine.class),
                mock(com.example.demo.config.LayoutProperties.class),
                mock(com.example.demo.inpaint.RefinedEraser.class),
                new com.example.demo.config.RefineProperties(),
                new ImageDamageDetector());
        Method m = ImageRenderService.class.getDeclaredMethod("expandRows", List.class, List.class);
        m.setAccessible(true);
        return (List<?>) m.invoke(svc, lines, translations);
    }

    private static OcrLine line(String text, int x, int y, int w, int h) {
        return new OcrLine(text, new Rectangle(x, y, w, h), List.of());
    }

    @Test
    @DisplayName("空译文的中文行仍保留在擦除列表中")
    void blankChineseStillInExpandRows() throws Exception {
        List<OcrLine> lines = List.of(
                line("产品型号介绍", 224, 75, 338, 61),
                line("双尾蝎无人机具备强大的武器系统和作战能力", 52, 237, 696, 170),
                line("TB001", 280, 871, 90, 62));
        List<String> translations = List.of(
                "Product Model Introduction",
                "",            // 中文未翻译，被置空
                "TB001");
        List<?> rows = expandRows(lines, translations);
        assertEquals(3, rows.size(), "三行都应进入擦除列表（含空译文中文行）");
        // 第二行是空译文的中文行：文字内容在 RenderRow.line() 里，toString 只打对象地址
        Object second = rows.get(1);
        java.lang.reflect.Field f = second.getClass().getDeclaredField("line");
        f.setAccessible(true);
        OcrLine secondLine = (OcrLine) f.get(second);
        assertTrue(secondLine.getText().contains("双尾蝎"),
                "空译文中文行必须仍在 expanded 中：" + secondLine.getText());
    }

    @Test
    @DisplayName("合并长段落空译文：整行作为一个擦除框（森宝详情-15 实测）")
    void blankMergedParagraphStillInExpandRows() throws Exception {
        OcrLine p1 = line("双尾蝎无人机具备强大的武器系统", 52, 237, 696, 60);
        OcrLine p2 = line("其12个挂架可以搭载多种武器", 52, 300, 696, 55);
        OcrLine merged = new OcrLine("双尾蝎无人机具备强大的武器系统 其12个挂架",
                new Rectangle(52, 237, 696, 170), List.of(), 1.0f, List.of(p1, p2));
        List<?> rows = expandRows(List.of(merged), List.of(""));
        assertEquals(1, rows.size(), "合并段落空译文时整行必须进入擦除列表");
        java.lang.reflect.Field f = rows.get(0).getClass().getDeclaredField("line");
        f.setAccessible(true);
        assertEquals(merged, f.get(rows.get(0)));
    }

    @Test
    @DisplayName("空译文的英文行不进擦除列表（保留原像素，设计行为）")
    void blankEnglishStaysOut() throws Exception {
        List<OcrLine> lines = List.of(line("AERIAL PHOTO", 648, 20, 144, 75));
        List<String> translations = List.of("");
        List<?> rows = expandRows(lines, translations);
        assertEquals(0, rows.size(), "英文行空译文时不进入擦除列表");
    }
}
