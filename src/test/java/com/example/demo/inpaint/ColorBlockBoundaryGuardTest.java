package com.example.demo.inpaint;

import com.example.demo.config.RefineProperties;
import com.example.demo.service.LamaInpaintService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.InputStream;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 色块交界擦除回归（2026-11-27，柴犬防撞贴真实详情图）。
 *
 * <p>历史缺陷：浅灰圆角条（RGB 232）上压深色文字「创意大肚防撞贴」，
 * 文字框 (168,188,144,27) 高仅 27px。{@code flatFill} 原来用固定 32px 采样窗口，
 * 且只采掩膜外像素——膨胀掩膜吃掉条内像素后，采样主要落在框外的白底（RGB 255），
 * 主色簇取成白色，平填把灰条擦出白色断裂；门/墙交界处同样擦出白色圆角补丁。</p>
 *
 * <p>修复：flatFill 采样优先纳入框内字缝（未被原始笔画掩膜覆盖的像素），
 * 让主色簇锚定真实色块；harmonicFill 增加窗口边界异色闸，跨色块时降级到 LaMa。</p>
 *
 * <p>测试口径：用 mock LaMa 把笔画统一填成「正确底色」，若代码错误地走了 flat
 * 平填成白色，mock 不会被用到，结果就是白洞——以此锁住缺陷不回归。</p>
 */
class ColorBlockBoundaryGuardTest {

    private static BufferedImage load(String name) throws Exception {
        try (InputStream in = ColorBlockBoundaryGuardTest.class
                .getResourceAsStream("/inpaint/" + name)) {
            if (in == null) throw new IllegalStateException("缺少测试资源: " + name);
            BufferedImage img = ImageIO.read(in);
            if (img == null) throw new IllegalStateException("图片解码失败: " + name);
            return img;
        }
    }

    /** mock LaMa：把窗口内掩膜像素填成指定颜色，模拟正确擦除 */
    private static RefinedEraser eraserWithLamaFill(int fillRgb, boolean verbose) {
        LamaInpaintService lama = mock(LamaInpaintService.class);
        when(lama.inpaintWindowNative(any(), any())).thenAnswer(inv -> {
            BufferedImage win = inv.getArgument(0);
            float[] mask = inv.getArgument(1);
            BufferedImage out = new BufferedImage(win.getWidth(), win.getHeight(),
                    BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            try {
                g.drawImage(win, 0, 0, null);
                g.setColor(new Color(fillRgb, fillRgb, fillRgb));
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
        props.setVerbose(verbose);
        return new RefinedEraser(lama, props);
    }

    /** 区域内平均亮度 */
    private static double meanLum(BufferedImage img, int x, int y, int w, int h) {
        double sum = 0;
        int n = 0;
        for (int yy = y; yy < y + h; yy++)
            for (int xx = x; xx < x + w; xx++) {
                int rgb = img.getRGB(xx, yy);
                sum += 0.299 * ((rgb >> 16) & 0xFF)
                        + 0.587 * ((rgb >> 8) & 0xFF)
                        + 0.114 * (rgb & 0xFF);
                n++;
            }
        return n == 0 ? 0 : sum / n;
    }

    @Test
    @DisplayName("柴犬详情-3：浅灰条上的深字擦除后，条内不会出现白洞")
    void grayBarNoWhiteHole() throws Exception {
        BufferedImage src = load("shiba-graybar.jpg");
        // 「创意大肚防撞贴」框，灰条本色约 232
        Rectangle box = new Rectangle(168, 188, 144, 27);
        BufferedImage out = eraserWithLamaFill(232, false).erase(src, List.of(box));

        // 取框内字所在的中心带（避开框边缘的灰条本色）
        double lum = meanLum(out, 175, 195, 130, 16);
        assertTrue(lum < 245,
                "擦除后被拉向白底形成白洞，亮度=" + String.format("%.1f", lum));
    }

    @Test
    @DisplayName("柴犬详情-5：门/墙交界的标题不会擦出白色补丁")
    void doorWallNoWhitePatch() throws Exception {
        BufferedImage src = load("shiba-doorwall.jpg");
        // 「柔软可爱 有效防撞」标题框，跨深色门与白墙
        Rectangle box = new Rectangle(33, 39, 284, 153);
        BufferedImage out = eraserWithLamaFill(120, false).erase(src, List.of(box));

        // 框内不应出现大片接近纯白（255）的像素
        int whiteCount = 0, total = 0;
        for (int y = box.y + 5; y < box.y + box.height - 5; y += 2)
            for (int x = box.x + 5; x < box.x + box.width - 5; x += 2) {
                int rgb = out.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
                if (r > 250 && g > 250 && b > 250) whiteCount++;
                total++;
            }
        double whiteRatio = whiteCount / (double) total;
        assertTrue(whiteRatio < 0.55,
                "标题区被擦出大片白色补丁，纯白占比=" + String.format("%.2f", whiteRatio));
    }
}
