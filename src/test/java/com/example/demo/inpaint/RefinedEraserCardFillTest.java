package com.example.demo.inpaint;

import com.example.demo.config.RefineProperties;
import com.example.demo.service.LamaInpaintService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 彩色卡片上「粗标题」的擦除回归（2026-11-29）。
 *
 * <p>历史缺陷：{@code cardFill} 固定按 10px 半径补笔画空洞，48px 以上的粗标题
 * 笔画内部补不到，白字会成块留下（森宝详情-3「功能详解」实测残留率 0.51）。
 * 现在改为「框内封闭空洞泛洪 + 卡片色回填」，本测试锁住粗笔画必须被完全擦净。</p>
 */
class RefinedEraserCardFillTest {

    private static final Rectangle BOX = new Rectangle(40, 20, 320, 120);
    private static final Color CARD = new Color(20, 45, 90);

    /** 深蓝卡片 + 两条 60px 粗白条，模拟超大号标题笔画。 */
    private static BufferedImage thickTitle() {
        BufferedImage image = new BufferedImage(400, 160, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(CARD);
            g.fillRect(20, 10, 360, 140);
            g.setColor(Color.WHITE);
            g.fillRect(70, 45, 60, 60);
            g.fillRect(180, 45, 60, 60);
        } finally {
            g.dispose();
        }
        return image;
    }

    @Test
    @DisplayName("卡片粗标题：笔画内部也必须回填卡片色，残留几乎为 0")
    void thickStrokesAreFilled() {
        BufferedImage source = thickTitle();
        RefinedEraser eraser = new RefinedEraser(mock(LamaInpaintService.class), new RefineProperties());
        BufferedImage erased = eraser.erase(source, List.of(BOX));

        assertEquals(CARD.getRGB() & 0xFFFFFF, erased.getRGB(100, 75) & 0xFFFFFF,
                "粗笔画内部仍残留白色，cardFill 没有补满封闭空洞");
        assertEquals(CARD.getRGB() & 0xFFFFFF, erased.getRGB(210, 75) & 0xFFFFFF,
                "第二条粗笔画内部仍残留白色");
        double residual = InpaintGate.inkResidualRatio(source, erased, BOX);
        assertTrue(residual < 0.1, "粗标题擦除后残存笔画比例应接近 0，实际 " + residual);
    }
}
