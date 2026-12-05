package com.example.demo.service;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.LayoutProperties;
import com.example.demo.config.RefineProperties;
import com.example.demo.edit.EditableBlock;
import com.example.demo.inpaint.InpaintGate;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.lang.reflect.Method;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * OCR 漏检半行补全回归（2026-11-28，迷你无人机主图-4）。
 *
 * <p>现场：胶囊标签「油门/左右遥控杆」被 OCR 只识别成「遥控杆」，擦除框只盖住
 * 第二行，第一行白字留在底图上。修复在 {@code ImageRenderService#expandToAdjacentStroke}
 * 里检测框上方连续多行高亮笔画，把擦除框扩上去。</p>
 *
 * <p>本测试锁定三件事：</p>
 * <ol>
 *   <li>暗底 + 上方连续白字行 → 框向上扩展覆盖；</li>
 *   <li>亮底（白卡片）上的高亮区 → 不扩展，避免误伤；</li>
 *   <li>单像素细引导线（非连续多行）→ 不扩展。</li>
 * </ol>
 */
class MissedLineExpandTest {

    private static final int W = 300, H = 220;

    private ImageRenderService service() {
        return new ImageRenderService(
                mock(LamaInpaintService.class), mock(InpaintQualityAuditor.class),
                mock(InpaintGate.class), mock(LamaProperties.class),
                mock(LayoutEngine.class), mock(LayoutProperties.class),
                mock(com.example.demo.inpaint.RefinedEraser.class), new RefineProperties(),
                new ImageDamageDetector());
    }

    private static BufferedImage darkBase() {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(new Color(35, 35, 35));
        g.fillRect(0, 0, W, H);
        g.dispose();
        return img;
    }

    /** 在指定行带内画一行白字（用宽度足够的矩形模拟笔画密集的一行）。 */
    private static void drawWhiteTextRow(BufferedImage img, int y, int height, int x, int width) {
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        // 模拟文字：若干分离的竖条，整体占满 width，而不是一条实心横线
        int strokes = 6;
        int sw = width / (strokes * 2);
        for (int i = 0; i < strokes; i++) {
            g.fillRect(x + i * (width / strokes), y, sw, height);
        }
        g.dispose();
    }

    private java.awt.Rectangle invoke(BufferedImage img, java.awt.Rectangle box)
            throws Exception {
        Method m = ImageRenderService.class.getDeclaredMethod("expandToAdjacentStroke",
                BufferedImage.class, java.awt.Rectangle.class, java.awt.Rectangle.class);
        m.setAccessible(true);
        return (java.awt.Rectangle) m.invoke(service(), img, box,
                new java.awt.Rectangle(0, 0, W, H));
    }

    @Test
    @DisplayName("暗底 + 上方连续白字行：擦除框向上扩展覆盖漏检半行")
    void expandsUpwardForMissedRow() throws Exception {
        BufferedImage img = darkBase();
        // 漏检行紧邻 OCR 框顶部：y=126..149，x=60..200（胶囊内两行字是连着的）
        drawWhiteTextRow(img, 126, 24, 60, 140);
        // OCR 只识别到下面一行：y=150..175
        java.awt.Rectangle box = new java.awt.Rectangle(60, 150, 140, 25);
        java.awt.Rectangle grown = invoke(img, box);
        assertTrue(grown.y < box.y, "框应向上扩展，实际 y=" + grown.y);
        assertTrue(grown.y <= 126, "应覆盖到漏检行顶部 126，实际 y=" + grown.y);
        assertEquals(box.y + box.height, grown.y + grown.height, "框底不应改变");
    }

    @Test
    @DisplayName("亮底白卡片：不扩展，避免误伤原图装饰")
    void skipsOnLightBackground() throws Exception {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, W, H);
        g.dispose();
        drawWhiteTextRow(img, 100, 24, 60, 140);
        java.awt.Rectangle box = new java.awt.Rectangle(60, 150, 140, 25);
        java.awt.Rectangle grown = invoke(img, box);
        assertEquals(box, grown, "亮底不应扩展");
    }

    @Test
    @DisplayName("单像素细引导线：不构成连续高亮带，不扩展")
    void skipsThinGuideLine() throws Exception {
        BufferedImage img = darkBase();
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        // 单像素竖线，从 y=120 到 y=148（框上方），不是多行文字带
        g.fillRect(120, 120, 1, 28);
        g.dispose();
        java.awt.Rectangle box = new java.awt.Rectangle(60, 150, 140, 25);
        java.awt.Rectangle grown = invoke(img, box);
        assertEquals(box, grown, "细引导线不应触发扩展");
    }

    @Test
    @DisplayName("暗底但无相邻笔画：不扩展")
    void skipsWhenNoAdjacentStroke() throws Exception {
        BufferedImage img = darkBase();
        java.awt.Rectangle box = new java.awt.Rectangle(60, 150, 140, 25);
        java.awt.Rectangle grown = invoke(img, box);
        assertEquals(box, grown, "无相邻笔画不应扩展");
    }

    /**
     * 森宝详情-3 回归：深蓝标签条上的白字框，其上方是浅灰飞机图片。
     * 图片高光亮度只有 137~153（非白字），旧版仅按「高亮像素数量」判定会把
     * 整片浅灰图片当成漏检白字行，把擦除框扩到整个八边形格子，抹掉标签底色。
     */
    @Test
    @DisplayName("暗底 + 整行纯白装饰线：不影响扩展（占比 100% 判为图形而非文字）")
    void skipsFullWidthWhiteLine() throws Exception {
        BufferedImage img = darkBase();
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        for (int y = 126; y < 149; y += 6) {
            g.fillRect(60, y, 140, 1);   // 整行纯白横线（商品图装饰边框）
        }
        g.dispose();
        java.awt.Rectangle box = new java.awt.Rectangle(60, 150, 140, 25);
        java.awt.Rectangle grown = invoke(img, box);
        assertEquals(box, grown, "整行纯白装饰线不应触发扩展");
    }

    @Test
    @DisplayName("暗底标签条 + 上方浅灰图片高光：不扩展（防吞掉商品图）")
    void skipsGrayPhotoHighlight() throws Exception {
        BufferedImage img = darkBase();
        Graphics2D g = img.createGraphics();
        // 模拟浅灰飞机蒙皮：亮度 145（低于白字阈值 185，但高于 ring+55）
        g.setColor(new Color(140, 146, 150));
        for (int y = 120; y < 149; y++) {
            for (int x = 60; x < 200; x++) {
                if ((x + y) % 5 != 0) {   // 制造纹理断层，模拟蒙皮接缝
                    g.fillRect(x, y, 1, 1);
                }
            }
        }
        g.dispose();
        java.awt.Rectangle box = new java.awt.Rectangle(60, 150, 140, 25);
        java.awt.Rectangle grown = invoke(img, box);
        assertEquals(box, grown, "浅灰图片高光不应触发扩展");
    }
}
