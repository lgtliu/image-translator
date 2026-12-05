package com.example.demo.inpaint;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.RefineProperties;
import com.example.demo.service.InpaintQualityAuditor;
import com.example.demo.service.LamaInpaintService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 门禁与 refine 擦除器的接线回归。
 *
 * <p>历史缺陷：{@code InpaintGate} 的生产构造器在 refine 分支调用了
 * {@code RefinedEraser.erase(source, boxes)} 两参方法，把二次修复的
 * {@code extraDilation} 静默丢弃。由于首遍与二次的输入完全一致，重擦结果
 * 字节级相同，「择优」永远选到同一张图，失败块无法被救回，只剩大量无效的
 * needsReview 告警。本测试锁住两条分支都必须消费该参数。</p>
 */
class InpaintGateRefineRoutingTest {

    private static final Rectangle BOX = new Rectangle(50, 20, 100, 60);

    /** 灰底 + 白色笔画：首遍返回「浅灰残留」（残留率 1.0），二次返回「灰底」（残留率 0）。 */
    private static BufferedImage image(Color ink) {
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

    @Test
    @DisplayName("refine 开启：首遍 extra=0、二次 extra=1，且不触碰旧 bucket 路径")
    void refineBranchPassesExtraDilation() {
        BufferedImage source = image(Color.WHITE);
        BufferedImage first = image(new Color(200, 210, 220));
        BufferedImage second = image(new Color(120, 140, 160));

        LamaInpaintService lama = mock(LamaInpaintService.class);
        RefinedEraser eraser = mock(RefinedEraser.class);
        RefineProperties refineProps = new RefineProperties();
        refineProps.setEnabled(true);
        when(eraser.erase(any(), any(), eq(0))).thenReturn(first);
        when(eraser.erase(any(), any(), eq(1))).thenReturn(second);

        LamaProperties props = new LamaProperties();
        props.setGate(true);
        props.setResidualThreshold(0.6);
        props.setMaxRetry(1);

        InpaintGate gate = new InpaintGate(lama, eraser, refineProps,
                new InpaintQualityAuditor(), props);
        InpaintReport report = gate.erase(source, List.of(BOX));

        verify(eraser).erase(any(), any(), eq(0));
        verify(eraser).erase(any(), any(), eq(1));
        verify(lama, never()).inpaint(any(), any(), org.mockito.ArgumentMatchers.anyInt());
        assertEquals(1, report.retryCount());
        assertFalse(report.hasNeedsReview(), "二次修复干净后不应留下 needsReview 告警");
    }

    @Test
    @DisplayName("refine 关闭：走旧 bucket 路径，同样透传 extraDilation")
    void bucketBranchStillPassesExtraDilation() {
        BufferedImage source = image(Color.WHITE);
        BufferedImage first = image(new Color(200, 210, 220));
        BufferedImage second = image(new Color(120, 140, 160));

        LamaInpaintService lama = mock(LamaInpaintService.class);
        RefinedEraser eraser = mock(RefinedEraser.class);
        RefineProperties refineProps = new RefineProperties();
        refineProps.setEnabled(false);
        when(lama.inpaint(any(), any(), eq(0))).thenReturn(first);
        when(lama.inpaint(any(), any(), eq(1))).thenReturn(second);

        LamaProperties props = new LamaProperties();
        props.setGate(true);
        props.setResidualThreshold(0.6);
        props.setMaxRetry(1);

        InpaintGate gate = new InpaintGate(lama, eraser, refineProps,
                new InpaintQualityAuditor(), props);
        InpaintReport report = gate.erase(source, List.of(BOX));

        verify(lama).inpaint(any(), any(), eq(0));
        verify(lama).inpaint(any(), any(), eq(1));
        verify(eraser, never()).erase(any(), any(), org.mockito.ArgumentMatchers.anyInt());
        assertEquals(1, report.retryCount());
        assertFalse(report.hasNeedsReview());
    }
}
