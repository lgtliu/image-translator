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
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 实景照片大标题 mask 回归（2026-11-28，木质 DIY 无人机主图）。
 *
 * <p>历史缺陷：白字压在高纹理树林上时，环带取到框外亮天空，框内暗背景整片超阈值，
 * 695×271 的标题框掩膜覆盖 88%，LaMa 擦出一整块灰矩形。新分支用局部底色 +
 * 中性墨色约束 + 连通域清理，把覆盖压到 37%。</p>
 *
 * <p>本测试用「彩色噪声照片 + 白色竖条文字」合成图锁定三件事：</p>
 * <ol>
 *   <li>实景分支触发后，掩膜不许糊满整框（&lt;70%）；</li>
 *   <li>白色笔画中心必须被覆盖（每条中心点至少 90% 命中）；</li>
 *   <li>关闭 mask-photo 后结果必须不同，防止分支被误删后测试静默通过。</li>
 * </ol>
 */
class PhotoTextMaskTest {

    private static final int W = 420, H = 240;
    private static final Rectangle BOX = new Rectangle(30, 40, 360, 160);

    /** 高纹理背景 + 两行白色竖条（模拟粗体标题），带轻微暗投影 */
    private static BufferedImage syntheticPhotoTitle() {
        BufferedImage img = new BufferedImage(W, H, BufferedImage.TYPE_INT_RGB);
        Random rnd = new Random(20261128L);
        int[][] palette = {
                {40, 70, 30}, {90, 120, 50}, {150, 170, 90},
                {70, 60, 40}, {110, 100, 70}, {25, 40, 22}, {175, 195, 155}
        };
        int cell = 24;
        for (int y = 0; y < H; y++) {
            for (int x = 0; x < W; x++) {
                int ci = Math.floorMod((x / cell) * 7 + (y / cell) * 13, palette.length);
                int[] base = palette[ci];
                int r = base[0] + rnd.nextInt(61) - 30;
                int g = base[1] + rnd.nextInt(61) - 30;
                int b = base[2] + rnd.nextInt(61) - 30;
                img.setRGB(x, y, clamp(r) << 16 | clamp(g) << 8 | clamp(b));
            }
        }
        Graphics2D g = img.createGraphics();
        try {
            for (int row = 0; row < 2; row++) {
                int top = 65 + row * 70;
                for (int i = 0; i < 7; i++) {
                    int left = 45 + i * 46;
                    g.setColor(new Color(20, 20, 20));
                    g.fillRect(left - 4, top - 4, 30, 44);
                    g.setColor(Color.WHITE);
                    g.fillRect(left, top, 22, 36);
                }
            }
        } finally {
            g.dispose();
        }
        return img;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(255, v));
    }

    private static RefinedEraser eraser(boolean photo) {
        LamaInpaintService lama = mock(LamaInpaintService.class);
        when(lama.inpaintWindowNative(any(), any())).thenAnswer(inv -> {
            BufferedImage win = inv.getArgument(0);
            float[] mask = inv.getArgument(1);
            BufferedImage out = new BufferedImage(win.getWidth(), win.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            try {
                g.drawImage(win, 0, 0, null);
                g.setColor(new Color(120, 130, 110));
                for (int y = 0; y < win.getHeight(); y++)
                    for (int x = 0; x < win.getWidth(); x++)
                        if (mask[y * win.getWidth() + x] > 0.5f) g.fillRect(x, y, 1, 1);
            } finally {
                g.dispose();
            }
            return out;
        });
        RefineProperties props = new RefineProperties();
        props.setGrain(false);
        props.setVerbose(false);
        props.setMaskPhotoEnabled(photo);
        return new RefinedEraser(lama, props);
    }

    private static double coverageInsideBox(byte[] mask) {
        long hit = 0, total = 0;
        for (int y = BOX.y; y < BOX.y + BOX.height; y++) {
            for (int x = BOX.x; x < BOX.x + BOX.width; x++) {
                total++;
                if (mask[y * W + x] != 0) hit++;
            }
        }
        return hit / (double) total;
    }

    @Test
    @DisplayName("实景分支：掩膜不成整框、白色笔画中心被覆盖")
    void photoMaskKeepsGlyphShape() {
        BufferedImage img = syntheticPhotoTitle();
        byte[] mask = new byte[W * H];
        eraser(true).erase(img, List.of(BOX), 0, mask);

        double coverage = coverageInsideBox(mask);
        assertTrue(coverage < 0.70, "实景掩膜不应糊满整框，实际覆盖=" + coverage);
        assertTrue(coverage > 0.03, "掩膜不应为空，实际覆盖=" + coverage);

        int hit = 0, total = 0;
        for (int row = 0; row < 2; row++) {
            for (int i = 0; i < 7; i++) {
                int cx = 45 + i * 46 + 11;
                int cy = 65 + row * 70 + 18;
                total++;
                if (mask[cy * W + cx] != 0) hit++;
            }
        }
        assertTrue(hit >= total * 0.9, "白色笔画中心覆盖率不足: " + hit + "/" + total);
    }

    @Test
    @DisplayName("关闭 mask-photo 后掩膜必须不同（防分支回退）")
    void legacySwitchChangesMask() {
        BufferedImage img = syntheticPhotoTitle();
        byte[] photoMask = new byte[W * H];
        byte[] legacyMask = new byte[W * H];
        eraser(true).erase(img, List.of(BOX), 0, photoMask);
        eraser(false).erase(img, List.of(BOX), 0, legacyMask);

        int diff = 0;
        for (int i = 0; i < photoMask.length; i++)
            if (photoMask[i] != legacyMask[i]) diff++;
        assertTrue(diff > W * H * 0.05, "开关前后掩膜差异过小: " + diff);
        assertTrue(coverageInsideBox(photoMask) <= coverageInsideBox(legacyMask),
                "实景分支覆盖不应大于旧路径");
        assertEquals(false, java.util.Arrays.equals(photoMask, legacyMask));
    }
}
