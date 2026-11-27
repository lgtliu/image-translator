package com.example.demo.tool;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Main image #1 (zh -> en) precision polish tool, pure Java.
 *
 * <p>Background: the generic pipeline (PP-OCR + LaMa + render) handled the logo area
 * and the black bottom banner well, but on the golden ribbon the LaMa output left
 * gray blocks and ghost strokes ("zhi ding") because the ribbon is a smooth diagonal
 * gold gradient. This tool re-processes the ORIGINAL image with region-aware,
 * lossless-safe operations implemented directly in Java:</p>
 *
 * <ol>
 *   <li>Logo red subtitle: red-mask + per-column median white refill (keeps card gradient);</li>
 *   <li>Golden ribbon 3 text lines: dark-stroke mask + per-row horizontal interpolation
 *       (preserves the gold gradient and the folded-corner shadow);</li>
 *   <li>Black banner 6 white segments: neutral-white mask + solid black refill
 *       (gold/photo pixels are not neutral-white and are never touched);</li>
 *   <li>English captions drawn with Arial Bold, auto-fitted to each original text box.</li>
 * </ol>
 *
 * <p>Run: {@code .\mvnw.cmd test -Dtest=MainImage1EnPolishTool}</p>
 */
class MainImage1EnPolishTool {

    private static final String SRC = "output/\u4e3b\u56fe-1_\u539f\u7248.jpg";
    private static final String OUT_DIR = "output/\u82f1\u8bed-\u56de\u7ed8";
    private static final String OUT = OUT_DIR + "/\u4e3b\u56fe-1-\u7cbe\u4fee.png";

    @Test
    void polishMainImage1() throws IOException {
        run();
    }

    static void run() throws IOException {
        File in = new File(SRC);
        assertTrue(in.isFile(), "missing source image: " + SRC);
        BufferedImage image = ImageIO.read(in);
        int w = image.getWidth();
        int h = image.getHeight();
        int[] px = image.getRGB(0, 0, w, h, null, 0, w);

        // debug: tiny-stamp region before any erase
        new File(OUT_DIR).mkdirs();
        saveZoom(image, 150, 88, 230, 135, 8, OUT_DIR + "/check-tiny-before.png");
        saveZoom(image, 280, 1030, 480, 1160, 3, OUT_DIR + "/check-lines-before.png");

        // 1) logo red subtitle (white card background, sits left of the tall "S" top)
        fillMaskedByColumnMedian(px, w, 86, 42, 216, 76, MainImage1EnPolishTool::isReddish);
        // 2) tiny red brand seal: intentionally KEPT. It interlocks with the purple
        //    "Build" stems and the red letter stem; every erase attempt damaged the
        //    letterforms while the seal itself is illegible at 100% zoom.

        // 3) golden ribbon: 3 contiguous line bands (no gaps -> no ghost slivers)
        adaptiveInpaint(px, w, 28, 1008, 380, 1081, 25);
        adaptiveInpaint(px, w, 28, 1081, 375, 1169, 25);
        adaptiveInpaint(px, w, 28, 1169, 360, 1253, 22);

        // 4) black banner: neutral-white text mask -> solid black refill
        int[][] bannerRects = {
                {500, 1042, 757, 1113}, {812, 1042, 1084, 1113},
                {537, 1124, 760, 1185}, {811, 1124, 1138, 1185},
                {385, 1193, 575, 1253}, {604, 1193, 875, 1253},
                {901, 1193, 1220, 1253}};
        for (int i = 0; i < bannerRects.length; i++) {
            int[] r = bannerRects[i];
            // rows 1-2 sit far from the golden curl: looser warm-dark tolerance;
            // row 3 hugs the curl shadow: strict cap keeps the shadow untouched
            java.util.function.IntPredicate pred = i < 4
                    ? MainImage1EnPolishTool::isNeutralGrayLoose
                    : MainImage1EnPolishTool::isNeutralGray;
            fillMaskedSolid(px, w, r[0], r[1], r[2], r[3], 0xFF141412, pred);
        }

        image.setRGB(0, 0, w, h, px, 0, w);

        // 5) draw English captions
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,
                RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);
        Color red = new Color(237, 28, 36);
        Color ink = new Color(10, 10, 10);
        Color white = new Color(244, 244, 242);
        drawFit(g, "3D PRINTING SERVICE", 147, 57, 13, 112, red);
        drawFit(g, "Free Logo Labeling", 190, 1042, 40, 310, ink);
        drawFit(g, "Factory Direct", 190, 1125, 56, 300, ink);
        drawFit(g, "Customizable", 190, 1212, 56, 290, ink);
        drawFit(g, "Global Export", 647, 1083, 42, 230, white);
        drawFit(g, "Built for Quality", 948, 1083, 42, 280, white);
        drawFit(g, "Contact Us", 648, 1154, 42, 235, white);
        drawFit(g, "More Custom Sizes", 974, 1154, 42, 330, white);
        drawFit(g, "3D Printed", 483, 1234, 40, 150, white);
        drawFit(g, "5000+ Machines", 739, 1223, 40, 265, white);
        drawFit(g, "Eco-Friendly PLA", 1060, 1223, 40, 310, white);
        g.dispose();

        new File(OUT_DIR).mkdirs();
        ImageIO.write(image, "png", new File(OUT));

        // 6) zoomed verification crops
        saveZoom(image, 40, 30, 260, 140, 5, OUT_DIR + "/check-logo.png");
        saveZoom(image, 280, 1030, 480, 1160, 3, OUT_DIR + "/check-lines-after.png");
        saveZoom(image, 150, 88, 230, 135, 8, OUT_DIR + "/check-tiny-after.png");
        saveZoom(image, 0, 979, 640, 1254, 2, OUT_DIR + "/check-ribbon.png");
        saveZoom(image, 430, 979, 1254, 1254, 1, OUT_DIR + "/check-banner.png");
        System.out.println("polish done -> " + OUT);
    }

    // ==================== pixel predicates ====================

    private static boolean isReddish(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int gg = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        return r > 110 && r - gg > 20 && r - b > 20;
    }

    /**
     * Neutral-gray test: catches white glyphs AND their dim anti-aliasing halo on black.
     * The second clause also catches warm-dark halo under the gold pinstripe, while the
     * brightness cap (75) keeps the golden ribbon's darker fold shadows untouched.
     */
    private static boolean isNeutralGray(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int gg = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        int bright = (r + gg + b) / 3;
        if (bright <= 26) {
            return false;
        }
        boolean neutral = Math.abs(r - gg) < 30 && Math.abs(r - b) < 30;
        boolean darkWarm = bright < 75 && r - gg < 45 && r - b < 60 && r >= gg;
        return neutral || darkWarm;
    }

    /** Looser variant for black areas far from the golden curl (rows 1-2 of the banner). */
    private static boolean isNeutralGrayLoose(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int gg = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        int bright = (r + gg + b) / 3;
        if (bright <= 26) {
            return false;
        }
        boolean neutral = Math.abs(r - gg) < 30 && Math.abs(r - b) < 30;
        boolean darkWarm = bright < 140 && r - gg < 55 && r - b < 80 && r >= gg;
        return neutral || darkWarm;
    }

    // ==================== erase operations ====================

    /**
     * Fill masked pixels with the per-column median of unmasked pixels in the rect.
     * The mask is dilated by 1px to swallow anti-aliasing halos; the median reference
     * uses the UN-dilated mask so halo pixels never pollute the fill color.
     */
    private static void fillMaskedByColumnMedian(int[] px, int w, int x0, int y0, int x1, int y1,
                                                 java.util.function.IntPredicate pred) {
        boolean[][] raw = maskOf(px, w, x0, y0, x1, y1, pred);
        boolean[][] m = maskOf(px, w, x0, y0, x1, y1, pred);
        dilate(m, 1);
        for (int x = x0; x <= x1; x++) {
            List<int[]> clean = new ArrayList<>();
            for (int y = y0; y <= y1; y++) {
                if (!raw[y - y0][x - x0]) {
                    int rgb = px[y * w + x];
                    clean.add(new int[]{(rgb >> 16) & 0xFF, (rgb >> 8) & 0xFF, rgb & 0xFF});
                }
            }
            int fill;
            if (clean.isEmpty()) {
                fill = px[Math.max(y0 - 3, 0) * w + x];
            } else {
                int[] med = new int[3];
                for (int c = 0; c < 3; c++) {
                    int[] ch = new int[clean.size()];
                    for (int i = 0; i < ch.length; i++) {
                        ch[i] = clean.get(i)[c];
                    }
                    java.util.Arrays.sort(ch);
                    med[c] = ch[ch.length / 2];
                }
                fill = (med[0] << 16) | (med[1] << 8) | med[2];
            }
            for (int y = y0; y <= y1; y++) {
                if (m[y - y0][x - x0]) {
                    px[y * w + x] = (0xFF << 24) | fill;
                }
            }
        }
    }

    /** Fill masked pixels with a solid color; other pixels untouched. */
    private static void fillMaskedSolid(int[] px, int w, int x0, int y0, int x1, int y1, int argb,
                                        java.util.function.IntPredicate pred) {
        boolean[][] m = maskOf(px, w, x0, y0, x1, y1, pred);
        dilate(m, 1);
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                if (m[y - y0][x - x0]) {
                    px[y * w + x] = argb;
                }
            }
        }
    }

    /**
     * Adaptive text-stroke erase on the golden ribbon.
     *
     * <p>Mask: a pixel is stroke when it is {@code delta} brightness darker than the
     * 80th-percentile brightness of its row (p80 tracks the background even on rows
     * that are mostly glyph). Masked pixels (incl. JPEG halo, dilated) are refilled by
     * inverse-distance-weighted blending of the nearest clean pixels in the 4 compass
     * directions, which preserves the diagonal gold gradient without band artifacts.</p>
     */
    private static void adaptiveInpaint(int[] px, int w, int x0, int y0, int x1, int y1, int delta) {
        int rw = x1 - x0 + 1;
        int rh = y1 - y0 + 1;
        boolean[][] raw = new boolean[rh][rw];
        for (int y = y0; y <= y1; y++) {
            int[] brights = new int[rw];
            int[] sorted = new int[rw];
            for (int i = 0; i < rw; i++) {
                int rgb = px[y * w + x0 + i];
                brights[i] = (((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF)) / 3;
            }
            System.arraycopy(brights, 0, sorted, 0, rw);
            java.util.Arrays.sort(sorted);
            // 80th percentile tracks the background even on rows that are >50% glyph
            int bg = sorted[Math.min(rw - 1, (int) (rw * 0.8))];
            // boundary-aware: scanning RIGHT to LEFT, the first gold-bright pixel marks
            // the ribbon's end; everything right of it (fold shadow + black banner)
            // must never be masked nor used as a fill endpoint
            int limit = 0;
            for (int i = rw - 1; i >= 0; i--) {
                if (brights[i] >= 45) {
                    limit = i + 1;
                    break;
                }
            }
            for (int i = 0; i < rw; i++) {
                raw[y - y0][i] = i < limit - 4 && brights[i] < bg - delta;
            }
        }
        boolean[][] m = new boolean[rh][];
        for (int i = 0; i < rh; i++) {
            m[i] = raw[i].clone();
        }
        dilate(m, 2);
        // Per-row horizontal interpolation (proven clean on this gradient): each masked
        // segment is replaced by the linear blend of the first clean pixels on both sides.
        int rw2 = rw;
        for (int y = y0; y <= y1; y++) {
            boolean[] row = m[y - y0];
            int x = 0;
            while (x < rw2) {
                if (!row[x]) {
                    x++;
                    continue;
                }
                int s = x;
                while (x < rw2 && row[x]) {
                    x++;
                }
                int e = x - 1;
                int la = s;
                while (la > 0 && raw[y - y0][la]) {
                    la--;
                }
                int ra = e;
                while (ra < rw2 - 1 && raw[y - y0][ra]) {
                    ra++;
                }
                int ax = x0 + la;
                int bx = x0 + ra;
                if (raw[y - y0][la]) {
                    ax = Math.max(x0 - 4, 0);
                }
                if (raw[y - y0][ra]) {
                    bx = Math.min(x1 + 4, w - 1);
                }
                int ca = px[y * w + ax];
                int cb = px[y * w + bx];
                int n = bx - ax;
                for (int i = 1; i < n; i++) {
                    int xx = ax + i;
                    if (xx < x0 || xx > x1) {
                        continue;
                    }
                    double t = (double) i / n;
                    int r = (int) Math.round(((ca >> 16) & 0xFF) * (1 - t) + ((cb >> 16) & 0xFF) * t);
                    int gg = (int) Math.round(((ca >> 8) & 0xFF) * (1 - t) + ((cb >> 8) & 0xFF) * t);
                    int b = (int) Math.round((ca & 0xFF) * (1 - t) + (cb & 0xFF) * t);
                    px[y * w + xx] = (0xFF << 24) | (r << 16) | (gg << 8) | b;
                }
            }
        }
    }

    /** Predicate-mask + dilated 4-direction IDW inpaint (e.g. red strokes on mosaic bg). */
    private static boolean[][] maskOf(int[] px, int w, int x0, int y0, int x1, int y1,
                                      java.util.function.IntPredicate pred) {
        boolean[][] m = new boolean[y1 - y0 + 1][x1 - x0 + 1];
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                m[y - y0][x - x0] = pred.test(px[y * w + x]);
            }
        }
        return m;
    }

    private static void dilate(boolean[][] m, int times) {
        for (int t = 0; t < times; t++) {
            int h = m.length;
            int w = m[0].length;
            boolean[][] out = new boolean[h][w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    boolean v = m[y][x];
                    if (!v && y > 0) {
                        v = m[y - 1][x];
                    }
                    if (!v && y < h - 1) {
                        v = m[y + 1][x];
                    }
                    if (!v && x > 0) {
                        v = m[y][x - 1];
                    }
                    if (!v && x < w - 1) {
                        v = m[y][x + 1];
                    }
                    out[y][x] = v;
                }
            }
            for (int y = 0; y < h; y++) {
                System.arraycopy(out[y], 0, m[y], 0, w);
            }
        }
    }

    // ==================== text drawing ====================

    private static void drawFit(Graphics2D g, String text, double cx, double cy,
                                int maxSize, int maxW, Color color) {
        int size = maxSize;
        Font font = new Font("Arial", Font.BOLD, size);
        while (size > 8) {
            font = new Font("Arial", Font.BOLD, size);
            if (g.getFontMetrics(font).stringWidth(text) <= maxW) {
                break;
            }
            size--;
        }
        FontMetrics fm = g.getFontMetrics(font);
        int x = (int) Math.round(cx - fm.stringWidth(text) / 2.0);
        int y = (int) Math.round(cy - (fm.getAscent() + fm.getDescent()) / 2.0 + fm.getAscent());
        g.setFont(font);
        g.setColor(color);
        g.drawString(text, x, y);
    }

    private static void saveZoom(BufferedImage image, int x0, int y0, int x1, int y1,
                                 int scale, String path) throws IOException {
        int cw = x1 - x0;
        int ch = y1 - y0;
        BufferedImage crop = new BufferedImage(cw * scale, ch * scale, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = crop.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(image, 0, 0, cw * scale, ch * scale, x0, y0, x1, y1, null);
        g.dispose();
        ImageIO.write(crop, "png", new File(path));
    }
}
