package com.example.demo.service;

import com.example.demo.model.DamageReport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 成图损伤检测的单元测试。
 *
 * <p>用合成图锁住四类判定的行为：干净擦除不得误报、擦除残留/平涂补丁/擦除越界
 * 必须被检出。测试不依赖 ONNX 模型。</p>
 */
class ImageDamageDetectorTest {

    private final ImageDamageDetector detector = new ImageDamageDetector();

    private static final Rectangle BOX = new Rectangle(50, 20, 100, 60);

    /** 灰底 + 中央白色笔画块。 */
    private static BufferedImage withInk(Color ink) {
        BufferedImage image = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(new Color(120, 140, 160));
            g.fillRect(0, 0, 200, 100);
            g.setColor(ink);
            g.fillRect(65, 35, 60, 25);
        } finally {
            g.dispose();
        }
        return image;
    }

    private static Rectangle bounds(BufferedImage image) {
        return new Rectangle(0, 0, image.getWidth(), image.getHeight());
    }

    @Test
    @DisplayName("擦除干净：无损伤、无需复核")
    void cleanEraseHasNoDamage() {
        BufferedImage original = withInk(Color.WHITE);
        BufferedImage cleaned = withInk(new Color(120, 140, 160));
        DamageReport report = detector.audit(original, cleaned, List.of(BOX), bounds(original));
        assertFalse(report.damaged(), "干净擦除被误判为损伤：" + report.issues());
        assertTrue(report.issues().isEmpty(), "不应产生任何损伤项：" + report.issues());
        assertEquals(1, report.checked());
    }

    @Test
    @DisplayName("原文完全没擦：检出擦除残留并判定有损伤")
    void untouchedTextIsDetected() {
        BufferedImage original = withInk(Color.WHITE);
        BufferedImage unchanged = withInk(Color.WHITE);
        DamageReport report = detector.audit(original, unchanged, List.of(BOX), bounds(original));
        assertTrue(report.damaged(), "原样保留的文字必须判为损伤");
        assertTrue(report.has("residual"), "缺少 residual 损伤项：" + report.issues());
    }

    @Test
    @DisplayName("纹理被抹成平涂：检出平涂补丁")
    void flatPatchIsDetected() {
        BufferedImage original = textured(200, 100);
        BufferedImage cleaned = textured(200, 100);
        Graphics2D g = cleaned.createGraphics();
        try {
            g.setColor(new Color(128, 128, 128));
            g.fillRect(BOX.x, BOX.y, BOX.width, BOX.height);
        } finally {
            g.dispose();
        }
        DamageReport report = detector.audit(original, cleaned, List.of(BOX), bounds(original));
        assertTrue(report.damaged(), "平涂补丁必须判为损伤");
        assertTrue(report.has("patch"), "缺少 patch 损伤项：" + report.issues());
    }

    @Test
    @DisplayName("文本框外像素被改动：检出擦除越界")
    void outsideChangeIsDetected() {
        BufferedImage original = solid(new Color(120, 140, 160));
        BufferedImage damaged = solid(new Color(120, 140, 160));
        Graphics2D g = damaged.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(150, 70, 40, 25);   // 远离 BOX，属于越界改动
        } finally {
            g.dispose();
        }
        DamageReport report = detector.audit(original, damaged, List.of(BOX), bounds(original));
        assertTrue(report.has("outside"), "越界改动必须被检出：" + report.issues());
    }

    /** 生成带高频纹理的合成图，模拟木纹、布纹、照片背景。 */
    private static BufferedImage textured(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int value = ((x / 3 + y / 3) % 2 == 0) ? 70 : 190;
                value += (int) (Math.sin(x * 0.3) * 12);
                value = Math.max(0, Math.min(255, value));
                image.setRGB(x, y, (value << 16) | (value << 8) | value);
            }
        }
        return image;
    }

    private static BufferedImage solid(Color color) {
        BufferedImage image = new BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(color);
            g.fillRect(0, 0, 200, 100);
        } finally {
            g.dispose();
        }
        return image;
    }
}
