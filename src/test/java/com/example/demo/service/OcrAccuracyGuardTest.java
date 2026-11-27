package com.example.demo.service;

import net.dreamlu.mica.ai.ppocr.engine.PPOcrV6Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 识别精度守卫单测：重试候选结构校验与大图分块几何。 */
class OcrAccuracyGuardTest {

    @Test
    @DisplayName("重试候选丢失数字时不采纳（编号 2025 不能被换成 O025）")
    void retryRejectsCandidateLosingDigits() {
        assertTrue(PpOcrEnhancer.preservesStructure("NO: 2025", "NO: 2026"));
        assertFalse(PpOcrEnhancer.preservesStructure("NO: 2025", "NO: O025"));
        assertFalse(PpOcrEnhancer.preservesStructure("阿里巴巴公益基金会", "阿里巴巴"));
        assertFalse(PpOcrEnhancer.preservesStructure("ABC", ""));
    }

    @Test
    @DisplayName("分块重叠区去重：同文本且高 IoU 的框只保留一个")
    void dedupeTiledOverlap() {
        PPOcrV6Result a = new PPOcrV6Result("Same", 0.9f, box(100, 100, 200, 40));
        PPOcrV6Result b = new PPOcrV6Result("Same", 0.9f, box(120, 100, 200, 40));
        PPOcrV6Result c = new PPOcrV6Result("Other", 0.9f, box(500, 100, 200, 40));
        PpOcrService service = new PpOcrService(new com.example.demo.config.PpOcrProperties(), null);

        assertEquals(2, service.dedupeTiledOverlap(List.of(a, b, c)).size());
    }

    private static int[][] box(int x, int y, int w, int h) {
        return new int[][]{{x, y}, {x + w, y}, {x + w, y + h}, {x, y + h}};
    }

    @Test
    @DisplayName("自适应小字：邻近小字框聚成一个区域，大字号框不参与")
    void smallTextRegionsCluster() {
        com.example.demo.config.PpOcrProperties properties =
                new com.example.demo.config.PpOcrProperties();
        properties.setDetSmallTextHeight(20);
        properties.setDetSmallTextMaxRegions(2);
        PpOcrService service = new PpOcrService(properties, null);
        List<PPOcrV6Result> results = List.of(
                new PPOcrV6Result("a", 0.8f, box(100, 100, 60, 10)),
                new PPOcrV6Result("b", 0.8f, box(170, 100, 60, 10)),
                new PPOcrV6Result("large", 0.9f, box(100, 300, 200, 50)));

        List<Rectangle> regions = service.smallTextRegions(results, 1000, 600);

        assertEquals(1, regions.size(), "两个邻近小字框应聚成一个区域");
        assertTrue(regions.get(0).contains(130, 105));
        assertTrue(regions.get(0).contains(200, 105));
        assertEquals(0, service.smallTextRegions(List.of(
                new PPOcrV6Result("large", 0.9f, box(100, 300, 200, 50))), 1000, 600).size());
    }

    @Test
    @DisplayName("大图分块：重叠切块覆盖整幅图，小图不分块")
    void tileRectsCoverWholeImage() {
        List<Rectangle> tiles = PpOcrService.tileRects(2560, 1200, 2000, 0.12f);

        assertEquals(2, tiles.size());
        assertEquals(0, tiles.get(0).x);
        assertEquals(560, tiles.get(1).x);
        for (Rectangle tile : tiles) {
            assertTrue(tile.x >= 0 && tile.y >= 0);
            assertTrue(tile.x + tile.width <= 2560 && tile.y + tile.height <= 1200);
        }
        assertTrue(tiles.get(0).x + tiles.get(0).width > tiles.get(1).x,
                "相邻块必须重叠，避免文字落在切缝上");

        assertEquals(1, PpOcrService.tileRects(1000, 800, 2000, 0.12f).size());
    }
}
