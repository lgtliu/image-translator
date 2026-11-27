package com.example.demo.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A4-3 残影质检门槛的单元测试。
 *
 * <p>用可控的合成图验证两类判定的正确性：纹理被抹平成单一颜色时要报警，
 * 原样保留的纹理与本来就是纯色的背景不得误报。</p>
 */
class InpaintQualityAuditorTest {

    private final InpaintQualityAuditor auditor = new InpaintQualityAuditor();

    @Test
    @DisplayName("框内纹理被抹平：判定为可见修补痕迹")
    void flatPatchIsDetected() {
        BufferedImage image = texturedImage(200, 200);
        Rectangle box = new Rectangle(60, 60, 80, 40);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(new Color(128, 128, 128));
            g.fillRect(box.x, box.y, box.width, box.height);
        } finally {
            g.dispose();
        }
        Rectangle bounds = new Rectangle(0, 0, image.getWidth(), image.getHeight());
        assertTrue(auditor.looksLikePatch(image, box, bounds), "平涂补丁未被检出");
        assertEquals(1, auditor.audit(image, java.util.List.of(box), bounds).suspicious().size());
    }

    @Test
    @DisplayName("纹理完整保留：不得误报")
    void intactTextureIsClean() {
        BufferedImage image = texturedImage(200, 200);
        Rectangle box = new Rectangle(60, 60, 80, 40);
        Rectangle bounds = new Rectangle(0, 0, image.getWidth(), image.getHeight());
        assertFalse(auditor.looksLikePatch(image, box, bounds), "完整纹理被误判为补丁");
        assertFalse(auditor.audit(image, java.util.List.of(box), bounds).hasSuspicious());
    }

    @Test
    @DisplayName("纯色背景：平坦是正常的，不得误报")
    void solidBackgroundIsClean() {
        BufferedImage image = new BufferedImage(200, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 200, 200);
        } finally {
            g.dispose();
        }
        Rectangle box = new Rectangle(60, 60, 80, 40);
        Rectangle bounds = new Rectangle(0, 0, image.getWidth(), image.getHeight());
        assertFalse(auditor.looksLikePatch(image, box, bounds), "纯色背景被误判为补丁");
    }

    /** 生成带高频纹理的合成图，模拟木纹、布纹等复杂背景。 */
    private BufferedImage texturedImage(int width, int height) {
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
}
