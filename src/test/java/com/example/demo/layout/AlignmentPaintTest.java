package com.example.demo.layout;

import com.example.demo.model.LineStructure;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 对齐锚点回归：右对齐/居中行译文缩短后仍保持在原图的右侧/中间。 */
class AlignmentPaintTest {

    @Test
    @DisplayName("右对齐：短译文贴右缘，左半框保持空白")
    void rightAlignedTextAnchorsRight() {
        Rectangle bounds = new Rectangle(50, 100, 200, 30);
        TextSlot slot = new TextSlot(bounds, 20f, 8f, 1, LineStructure.Alignment.RIGHT);
        BufferedImage canvas = blankCanvas();
        Graphics2D g = canvas.createGraphics();
        try {
            new TextPainter().paint(g, "OK", slot, Color.BLACK, new Font("Arial", Font.PLAIN, 12));
        } finally {
            g.dispose();
        }

        assertTrue(darkPixels(canvas, new Rectangle(50, 100, 200, 30)) > 3, "右侧应有译文笔画");
        assertEquals(0, darkPixels(canvas, new Rectangle(50, 100, 100, 30)),
                "右对齐译文不应落在左半框");
    }

    @Test
    @DisplayName("居中：短译文围绕槽位中心，左右边缘留白相近")
    void centerAlignedTextAnchorsCenter() {
        Rectangle bounds = new Rectangle(50, 100, 200, 30);
        TextSlot slot = new TextSlot(bounds, 20f, 8f, 1, LineStructure.Alignment.CENTER);
        BufferedImage canvas = blankCanvas();
        Graphics2D g = canvas.createGraphics();
        try {
            new TextPainter().paint(g, "OK", slot, Color.BLACK, new Font("Arial", Font.PLAIN, 12));
        } finally {
            g.dispose();
        }

        int left = darkPixels(canvas, new Rectangle(50, 100, 70, 30));
        int right = darkPixels(canvas, new Rectangle(180, 100, 70, 30));
        int middle = darkPixels(canvas, new Rectangle(120, 100, 60, 30));
        assertTrue(middle > 3, "居中译文应落在中间区域");
        assertEquals(0, left + right, "居中译文不应贴到两侧边缘");
    }

    private static BufferedImage blankCanvas() {
        BufferedImage canvas = new BufferedImage(400, 220, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = canvas.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, canvas.getWidth(), canvas.getHeight());
        } finally {
            g.dispose();
        }
        return canvas;
    }

    private int darkPixels(BufferedImage image, Rectangle area) {
        int count = 0;
        for (int y = area.y; y < area.y + area.height; y++) {
            for (int x = area.x; x < area.x + area.width; x++) {
                int rgb = image.getRGB(x, y) & 0xFFFFFF;
                if (((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF) < 200) {
                    count++;
                }
            }
        }
        return count;
    }
}
