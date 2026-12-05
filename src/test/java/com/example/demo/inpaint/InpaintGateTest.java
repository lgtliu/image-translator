package com.example.demo.inpaint;

import com.example.demo.config.LamaProperties;
import com.example.demo.service.InpaintQualityAuditor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 擦除门禁单元测试（方案阶段1 / S5）。
 *
 * <p>通过 Engine 接缝注入桩执行器，不需要加载真实 ONNX 模型即可验证：</p>
 * <ol>
 *   <li>residualRatio 的笔画保留率口径；</li>
 *   <li>一次修复即干净：无告警、无 skip、不触发二次修复；</li>
 *   <li>二次修复成功：retryCount=1、无 skip；</li>
 *   <li>二次修复仍失败：skip=true、needsReview 告警、该块保留原图像素。</li>
 * </ol>
 */
class InpaintGateTest {

    /** 构造一张灰底 + 白色笔画矩形（模拟文字）的测试图。 */
    private static BufferedImage inkImage(Color ink) {
        BufferedImage image = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(new Color(120, 140, 160));
            g.fillRect(0, 0, 200, 100);
            g.setColor(ink);
            // 笔画约占框面积 25%（真实场景文字占比通常 <30%），
            // 保证框内中位底色落在背景上而不是笔画上
            g.fillRect(65, 35, 60, 25);
        } finally {
            g.dispose();
        }
        return image;
    }

    private static final Rectangle BOX = new Rectangle(50, 20, 100, 60);

    @Test
    @DisplayName("S5 笔画保留率：完全擦除为 0，未擦除接近 1")
    void residualRatioBounds() {
        BufferedImage before = inkImage(Color.WHITE);
        BufferedImage clean = inkImage(new Color(120, 140, 160));   // 笔画被擦成背景色
        assertEquals(0.0, InpaintGate.residualRatio(before, clean, BOX), 1e-9,
                "擦除干净时保留率必须为 0");
        assertEquals(1.0, InpaintGate.residualRatio(before, before, BOX), 0.2,
                "未擦除时保留率应接近 1");
    }

    @Test
    @DisplayName("一次修复即干净：不触发二次修复，无 skip")
    void firstPassClean() {
        BufferedImage source = inkImage(Color.WHITE);
        BufferedImage clean = inkImage(new Color(120, 140, 160));
        int[] calls = {0};
        LamaProperties props = new LamaProperties();
        props.setGate(true);
        InpaintGate gate = new InpaintGate(
                (src, boxes, extra) -> {
                    calls[0]++;
                    assertEquals(0, extra, "一次成功不应触发额外膨胀");
                    return clean;
                },
                new InpaintQualityAuditor(), props);

        InpaintReport report = gate.erase(source, List.of(BOX));
        assertEquals(1, calls[0], "干净场景只应执行一次修复");
        assertEquals(0, report.retryCount());
        assertFalse(report.hasNeedsReview());
        assertFalse(report.skip()[0]);
    }

    @Test
    @DisplayName("二次修复成功：retryCount=1 且该块可绘制")
    void retrySucceeds() {
        BufferedImage source = inkImage(Color.WHITE);
        BufferedImage dirty = inkImage(new Color(200, 210, 220));   // 第一遍残留浅笔画
        BufferedImage clean = inkImage(new Color(120, 140, 160));
        LamaProperties props = new LamaProperties();
        props.setGate(true);
        props.setMaxRetry(1);
        InpaintGate gate = new InpaintGate(
                (src, boxes, extra) -> extra == 0 ? dirty : clean,
                new InpaintQualityAuditor(), props);

        InpaintReport report = gate.erase(source, List.of(BOX));
        assertEquals(1, report.retryCount(), "失败块应触发一次二次修复");
        assertFalse(report.skip()[0], "二次修复成功后不应跳过该块");
        assertFalse(report.hasNeedsReview());
    }

    @Test
    @DisplayName("二次修复仍失败：不 skip、保留擦除结果供译文覆盖、给出 needsReview 告警")
    void retryStillFailsKeepsOriginal() {
        BufferedImage source = inkImage(Color.WHITE);
        BufferedImage dirty = inkImage(new Color(200, 210, 220));
        LamaProperties props = new LamaProperties();
        props.setGate(true);
        props.setMaxRetry(1);
        InpaintGate gate = new InpaintGate(
                (src, boxes, extra) -> dirty,       // 永远修不干净
                new InpaintQualityAuditor(), props);

        InpaintReport report = gate.erase(source, List.of(BOX));
        assertFalse(report.skip()[0], "新契约：失败块也不能 skip，译文必须绘制");
        assertTrue(report.hasNeedsReview());
        assertTrue(report.warnings().stream().anyMatch(w -> w.startsWith("inpaint:needsReview")),
                "warnings 必须包含 needsReview：" + report.warnings());
        // 失败块保留的是擦除结果，不是原图像素——否则译文会被原文盖住
        int rgb = report.image().getRGB(100, 50);
        assertEquals(new Color(200, 210, 220).getRGB() & 0xFFFFFF, rgb & 0xFFFFFF,
                "失败块应保留擦除结果（供译文覆盖），不能回贴原图白色笔画");
    }

    @Test
    @DisplayName("maxRetry=0：不执行二次修复，失败块仍保留擦除结果供译文绘制")
    void noRetryConfigSkipsImmediately() {
        BufferedImage source = inkImage(Color.WHITE);
        BufferedImage dirty = inkImage(new Color(200, 210, 220));
        LamaProperties props = new LamaProperties();
        props.setGate(true);
        props.setMaxRetry(0);
        int[] calls = {0};
        InpaintGate gate = new InpaintGate(
                (src, boxes, extra) -> {
                    calls[0]++;
                    return dirty;
                },
                new InpaintQualityAuditor(), props);

        InpaintReport report = gate.erase(source, List.of(BOX));
        assertEquals(1, calls[0], "maxRetry=0 时只应执行一次修复");
        assertEquals(0, report.retryCount());
        assertFalse(report.skip()[0], "maxRetry=0 时失败块也不 skip，译文必须绘制");
        assertTrue(report.hasNeedsReview());
    }

    @Test
    @DisplayName("残存笔画口径：完全擦除为 0，原样保留接近 1")
    void inkResidualBounds() {
        BufferedImage before = inkImage(Color.WHITE);
        BufferedImage clean = inkImage(new Color(120, 140, 160));
        assertEquals(0.0, InpaintGate.inkResidualRatio(before, clean, BOX), 0.15,
                "擦除干净时不应检测到残存笔画");
        assertEquals(1.0, InpaintGate.inkResidualRatio(before, before, BOX), 0.15,
                "原样保留时必须判定为笔画还在");
    }

    /** 两段白色笔画：左段可被擦掉，右段模拟掩膜漏掉。 */
    private static BufferedImage twoBars(Color left, Color right) {
        BufferedImage image = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(new Color(120, 140, 160));
            g.fillRect(0, 0, 200, 100);
            g.setColor(left);
            g.fillRect(62, 35, 24, 25);
            g.setColor(right);
            g.fillRect(114, 35, 24, 25);
        } finally {
            g.dispose();
        }
        return image;
    }

    @Test
    @DisplayName("掩膜漏掉半行：残留率低但残存笔画高，门禁应扩大 mask 重擦")
    void missedStrokeTriggersRetry() {
        Color bg = new Color(120, 140, 160);
        BufferedImage source = twoBars(Color.WHITE, Color.WHITE);
        BufferedImage partial = twoBars(bg, Color.WHITE);   // 只擦了左段
        BufferedImage clean = twoBars(bg, bg);
        LamaProperties props = new LamaProperties();
        props.setGate(true);
        props.setMaxRetry(1);
        props.setResidualThreshold(0.35);
        props.setInkResidualThreshold(0.25);
        InpaintGate gate = new InpaintGate(
                (src, boxes, extra) -> extra == 0 ? partial : clean,
                new InpaintQualityAuditor(), props);

        InpaintReport report = gate.erase(source, List.of(BOX));
        assertEquals(1, report.retryCount(), "残存笔画应触发二次修复");
        assertFalse(report.hasNeedsReview(), "重擦干净后不应留下 needsReview：" + report.warnings());
        // 右段必须被擦成底色（而不是保留白色笔画）
        int rgb = report.image().getRGB(126, 47) & 0xFFFFFF;
        assertEquals(bg.getRGB() & 0xFFFFFF, rgb, "漏掉的右半段没有被擦除");
    }

    /** 构造强纹理照片背景（灰度跨度大），模拟真实营销图中的人物/图案。 */
    private static BufferedImage texturedBackground(int w, int h) {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(42);   // 固定种子保证测试可重复
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = 120 + (int) (55 * Math.sin(x * 0.13) + 45 * Math.cos(y * 0.11))
                        + random.nextInt(21) - 10;
                v = Math.max(0, Math.min(255, v));
                image.setRGB(x, y, new Color(v, v, v).getRGB());
            }
        }
        return image;
    }

    private static BufferedImage copyOf(BufferedImage src) {
        BufferedImage copy = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = copy.createGraphics();
        try {
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return copy;
    }

    @Test
    @DisplayName("复杂照片背景：擦掉文字但保留纹理时不应误判为擦除失败")
    void complexBackgroundDoesNotBlockTranslation() {
        BufferedImage background = texturedBackground(240, 120);
        BufferedImage withText = copyOf(background);
        Graphics2D g = withText.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(90, 40, 60, 20);   // 模拟文字笔画（约占框面积 24%）
        } finally {
            g.dispose();
        }
        Rectangle box = new Rectangle(70, 25, 100, 50);
        // 旧算法把照片纹理也当成笔画，保留率会 >1；新算法只评价被改动的笔画像素
        double ratio = InpaintGate.residualRatio(withText, background, box);
        assertTrue(ratio < 0.35, "照片背景下擦掉文字应判定为成功，实际保留率=" + ratio);

        LamaProperties props = new LamaProperties();
        props.setGate(true);
        props.setMaxRetry(1);
        InpaintGate gate = new InpaintGate(
                (src, boxes, extra) -> background,   // 桩：笔画被擦掉、纹理完整保留
                new InpaintQualityAuditor(), props);
        InpaintReport report = gate.erase(withText, List.of(box));
        assertFalse(report.skip()[0], "擦除成功时不能保留原文、必须允许绘制译文");
        assertFalse(report.hasNeedsReview());
    }
}
