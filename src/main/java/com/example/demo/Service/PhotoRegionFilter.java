package com.example.demo.service;

import com.example.demo.model.OcrLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 商品照片内印刷文字保护（第六批）。
 *
 * <p><b>动机</b>：包装盒/商品照片上的印刷字（盒面「轰20」「SEMBO」「森宝积木」）会被
 * OCR 当作页面文字检出并进入擦除回填链路。照片纹理无法被 LaMa / 平涂路径重建，
 * 实测会把商品图毁成白色平涂块加巨大回填字（详情-10/20/21「包装展示」页）。</p>
 *
 * <p><b>判据</b>：设计稿的彩色区域是大尺度平滑渐变——局部块内色相单一、边缘稀疏；
 * 照片是多色混杂加高频纹理。因此以大块（缩略图上 48px）为单位统计三个量：</p>
 * <ul>
 *   <li>彩色像素占比（S&gt;70 且 V&gt;60）；</li>
 *   <li>色相多样性：30° 一桶，占比 ≥8% 的桶数（渐变底只有 1 桶，照片 ≥2 桶）；</li>
 *   <li>边缘密度（亮度一阶差分 &gt;60 的像素占比）。</li>
 * </ul>
 * 三者同时达标才算照片块。连通域面积 ≥ 图像 4%，且组件在自身外接矩形内足够致密时，
 * 按外接矩形整体纳入（盒状照片是四连通整体，仅保留组件会漏掉盒面单色区域）。
 *
 * <p><b>动作</b>：OCR 行与照片区重叠 ≥50% 即整行跳过——不擦、不翻、不回写，
 * 原像素零损耗。「宁可保留原文」与 {@code RefinedEraser} 的 skip-product-small /
 * skip-white-panel 同一哲学。</p>
 */
public final class PhotoRegionFilter {

    private static final Logger log = LoggerFactory.getLogger(PhotoRegionFilter.class);

    /** 分析用缩略图宽度（像素），决定统计粒度与耗时。 */
    private static final int TARGET_WIDTH = 360;
    /** 照片判定块尺寸（缩略图像素）。 */
    private static final int BLOCK = 48;
    /** 块内彩色像素占比阈值。 */
    private static final double SAT_FRAC = 0.10;
    /** 块内边缘像素占比阈值。 */
    private static final double EDGE_FRAC = 0.02;
    /** 块内显著色相桶数下限（≥2 才可能判照片）。 */
    private static final int DIVERSE_BINS = 2;
    /** 照片连通域最小面积（占全图块数比例）。 */
    private static final double MIN_REGION_FRAC = 0.04;
    /** 组件外接矩形纳入整块所需的最小致密度。 */
    private static final double FILL_DENSITY = 0.40;
    /** 外接矩形填充的面积上限（占全图块数比例），超出退回逐块纳入。 */
    private static final double MAX_FILL_FRAC = 0.45;
    /** 行被判入照片区所需的最小重叠块比例。 */
    private static final double LINE_OVERLAP = 0.5;

    private PhotoRegionFilter() {
    }

    /**
     * 滤除落在商品照片区域内的 OCR 行。
     *
     * @param lines 待过滤的 OCR 行
     * @param image 原图（用于纹理/色彩统计）
     * @return 过滤后的行；图像不可用或未检出照片区时原样返回
     */
    public static List<OcrLine> filter(List<OcrLine> lines, BufferedImage image) {
        return filter(lines, image, null);
    }

    /**
     * P2-2：带跳过计数的过滤入口。
     *
     * @param skippedOut 长度为 1 的计数器；非空时写入本次跳过的行数
     */
    public static List<OcrLine> filter(List<OcrLine> lines, BufferedImage image, int[] skippedOut) {
        if (skippedOut != null && skippedOut.length > 0) {
            skippedOut[0] = 0;
        }
        if (image == null || lines == null || lines.isEmpty()) {
            return lines;
        }
        int w = image.getWidth();
        int h = image.getHeight();
        if (w < 96 || h < 96) {
            return lines;
        }
        int tw = TARGET_WIDTH;
        int th = Math.max(1, (int) Math.round(h * (double) TARGET_WIDTH / w));
        int step = Math.max(1, w / tw);

        // 最近邻采样 + HSV/亮度统计
        int[] lum = new int[th * tw];
        int[] satArr = new int[th * tw];
        int[] hueArr = new int[th * tw];
        for (int y = 0; y < th; y++) {
            int sy = Math.min(h - 1, y * h / th);
            for (int x = 0; x < tw; x++) {
                int sx = Math.min(w - 1, x * step);
                int rgb = image.getRGB(sx, sy);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int max = Math.max(r, Math.max(g, b));
                int min = Math.min(r, Math.min(g, b));
                int idx = y * tw + x;
                lum[idx] = (r * 299 + g * 587 + b * 114) / 1000;
                satArr[idx] = max == 0 ? 0 : (max - min) * 255 / max;
                hueArr[idx] = hueBin(r, g, b, max, min);
            }
        }

        int bw = Math.max(1, tw / BLOCK);
        int bh = Math.max(1, th / BLOCK);
        boolean[] photo = new boolean[bh * bw];
        for (int i = 0; i < bh; i++) {
            for (int j = 0; j < bw; j++) {
                photo[i * bw + j] = isPhotoBlock(lum, satArr, hueArr, tw, i, j, BLOCK);
            }
        }

        boolean[] region = photoRegions(photo, bw, bh);
        if (!hasAny(region)) {
            return lines;
        }

        List<OcrLine> kept = new ArrayList<>(lines.size());
        int skipped = 0;
        for (OcrLine line : lines) {
            /*
             * P0-3：区域级照片判定保留，但压在纯色标签板上的设计文字必须例外。
             * localPlate 用行框外圈的主色占比/色度/纹理能量判断是否为设计标签板，
             * 避免机械狗橙色卖点标签整组漏译，同时继续保护织物/包装上的实拍小字。
             */
            if (insidePhotoRegion(line.getBounds(), region, bw, bh, w, h)
                    && !ringExempt(image, line.getBounds())
                    && !isLocalPlate(image, line.getBounds())) {
                skipped++;
                log.info("照片区文字保护：跳过「{}」@ {}", line.getText(), line.getBounds());
                continue;
            }
            kept.add(line);
        }
        if (skippedOut != null && skippedOut.length > 0) {
            skippedOut[0] = skipped;
        }
        if (skipped > 0) {
            log.info("照片区过滤：{} 行中跳过 {} 行（商品照片内的印刷文字不参与擦除回写）",
                    lines.size(), skipped);
        }
        return kept;
    }

    /** 单块是否判为照片：彩色占比、色相多样性、边缘密度三条件同时满足。 */
    private static boolean isPhotoBlock(int[] lum, int[] sat, int[] hue, int tw,
                                        int bi, int bj, int block) {
        int colorful = 0;
        int edges = 0;
        int[] bins = new int[6];
        int total = 0;
        int h0 = bi * block;
        int w0 = bj * block;
        for (int y = h0; y < h0 + block; y++) {
            for (int x = w0; x < w0 + block; x++) {
                int idx = y * tw + x;
                total++;
                if (sat[idx] > 70 && hue[idx] >= 0) {
                    colorful++;
                    bins[hue[idx]]++;
                }
                boolean hasX = x > 0 && x < tw - 1;
                int dx = hasX ? Math.abs(lum[idx + 1] - lum[idx - 1]) : 0;
                int dy = (y > 0 && idx + tw < lum.length)
                        ? Math.abs(lum[idx + tw] - lum[idx - tw]) : 0;
                if (Math.max(dx, dy) > 60) {
                    edges++;
                }
            }
        }
        if (total == 0) {
            return false;
        }
        if (colorful < (int) (SAT_FRAC * total) || colorful < block) {
            return false;
        }
        if (edges < (int) (EDGE_FRAC * total)) {
            return false;
        }
        int diverse = 0;
        for (int b : bins) {
            if (b >= 0.08 * colorful) {
                diverse++;
            }
        }
        return diverse >= DIVERSE_BINS;
    }

    /**
     * 照片区连通域整合：面积达标；组件在自身外接矩形内足够致密时按矩形整体纳入
     * （盒状照片是四连通整体，仅保留种子块会漏掉盒面的单色印刷区域）。
     */
    private static boolean[] photoRegions(boolean[] photo, int bw, int bh) {
        boolean[] keep = new boolean[photo.length];
        boolean[] visited = new boolean[photo.length];
        int total = bw * bh;
        int minArea = (int) Math.ceil(total * MIN_REGION_FRAC);
        int[] stack = new int[photo.length];
        for (int start = 0; start < photo.length; start++) {
            if (!photo[start] || visited[start]) {
                continue;
            }
            int count = 0;
            int minX = bw, maxX = -1, minY = bh, maxY = -1;
            int sp = 0;
            stack[sp++] = start;
            visited[start] = true;
            List<Integer> cells = new ArrayList<>();
            while (sp > 0) {
                int cur = stack[--sp];
                cells.add(cur);
                count++;
                int cy = cur / bw;
                int cx = cur % bw;
                minX = Math.min(minX, cx);
                maxX = Math.max(maxX, cx);
                minY = Math.min(minY, cy);
                maxY = Math.max(maxY, cy);
                if (cx > 0 && photo[cur - 1] && !visited[cur - 1]) {
                    visited[cur - 1] = true;
                    stack[sp++] = cur - 1;
                }
                if (cx < bw - 1 && photo[cur + 1] && !visited[cur + 1]) {
                    visited[cur + 1] = true;
                    stack[sp++] = cur + 1;
                }
                if (cy > 0 && photo[cur - bw] && !visited[cur - bw]) {
                    visited[cur - bw] = true;
                    stack[sp++] = cur - bw;
                }
                if (cy < bh - 1 && photo[cur + bw] && !visited[cur + bw]) {
                    visited[cur + bw] = true;
                    stack[sp++] = cur + bw;
                }
            }
            if (count < minArea) {
                continue;
            }
            int rw = maxX - minX + 1;
            int rh = maxY - minY + 1;
            double density = (double) count / (rw * rh);
            // 外接矩形填充还须限制面积：多面板拼图（六宫格）的稀疏组件外接矩形会
            // 横跨面板间的页面文字带，整块填充会把面板下方的说明文字误标进照片区
            // （详情-3 实测）。超过上限退回逐块纳入。
            if (density >= FILL_DENSITY && (double) rw * rh <= total * MAX_FILL_FRAC) {
                for (int y = minY; y <= maxY; y++) {
                    for (int x = minX; x <= maxX; x++) {
                        keep[y * bw + x] = true;
                    }
                }
            } else {
                for (int cell : cells) {
                    keep[cell] = true;
                }
            }
        }
        return keep;
    }

    /** 行框与照片区的重叠块占比是否达到跳过阈值。 */
    private static boolean insidePhotoRegion(Rectangle bounds, boolean[] region,
                                             int bw, int bh, int imgW, int imgH) {
        if (bounds == null || region == null || !hasAny(region)) {
            return false;
        }
        int bx0 = clamp((int) ((double) bounds.x * bw / imgW), 0, bw - 1);
        int bx1 = clamp((int) ((double) (bounds.x + bounds.width) * bw / imgW), 0, bw - 1);
        int by0 = clamp((int) ((double) bounds.y * bh / imgH), 0, bh - 1);
        int by1 = clamp((int) ((double) (bounds.y + bounds.height) * bh / imgH), 0, bh - 1);
        int total = 0;
        int hit = 0;
        for (int y = by0; y <= by1; y++) {
            for (int x = bx0; x <= bx1; x++) {
                total++;
                if (region[y * bw + x]) {
                    hit++;
                }
            }
        }
        return total > 0 && (double) hit / total >= LINE_OVERLAP;
    }

    /**
     * 环带豁免：行虽落在照片区，但其外圈邻域以低饱和像素为主时视为设计文字。
     *
     * <p>动机：六宫格/卡片布局的说明字幕紧贴面板下缘，48px 统计块会同时罩住
     * 面板彩色底缘和字幕带，把设计字幕误判进照片区（详情-3 实测）。字幕带的
     * 环带大部分是单色页面底（彩色占比 ~0.05），而照片内印刷字的环带仍是照片
     * 本体（实测盒面大字 0.26、徽章 0.35+），以 0.20 分界做豁免——
     * over-protection 会让字幕丢翻译，under-protection 会毁商品图，
     * 两者取保护与完整性的平衡。</p>
     */
    private static boolean ringExempt(BufferedImage image, Rectangle bounds) {
        if (image == null || bounds == null) {
            return false;
        }
        int pad = Math.max(24, (int) (bounds.height * 2.0));
        int x0 = Math.max(0, bounds.x - pad);
        int y0 = Math.max(0, bounds.y - pad);
        int x1 = Math.min(image.getWidth(), bounds.x + bounds.width + pad);
        int y1 = Math.min(image.getHeight(), bounds.y + bounds.height + pad);
        if (x1 - x0 < 8 || y1 - y0 < 8) {
            return false;
        }
        int colorful = 0;
        int total = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                boolean insideStroke = x >= bounds.x && x < bounds.x + bounds.width
                        && y >= bounds.y && y < bounds.y + bounds.height;
                if (insideStroke) {
                    continue;
                }
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int max = Math.max(r, Math.max(g, b));
                int min = Math.min(r, Math.min(g, b));
                int s = max == 0 ? 0 : (max - min) * 255 / max;
                total++;
                if (s > 90 && max > 60) {
                    colorful++;
                }
            }
        }
        return total > 0 && (double) colorful / total < 0.20;
    }

    /**
     * P0-3：逐行判断 OCR 行是否压在「纯色设计标签板」上。
     *
     * <p>取行框外圈 1.2× 行高邻域，按 RGB 32 级量化统计主色桶占比与主色饱和度；
     * 主色占比 ≥0.65 且 chroma ≥30 且纹理能量不过高时，视为标签板，
     * 即使落在照片区内也应翻译。实拍印刷字所在区域颜色分散，无法命中。</p>
     */
    private static boolean isLocalPlate(BufferedImage image, Rectangle bounds) {
        if (image == null || bounds == null || bounds.width < 4 || bounds.height < 4) return false;
        int pad = Math.max(12, (int) (bounds.height * 1.2));
        int x0 = Math.max(0, bounds.x - pad);
        int y0 = Math.max(0, bounds.y - pad);
        int x1 = Math.min(image.getWidth(), bounds.x + bounds.width + pad);
        int y1 = Math.min(image.getHeight(), bounds.y + bounds.height + pad);
        int[] buckets = new int[8 * 8 * 8];
        long[] sums = new long[8 * 8 * 8 * 3];
        int total = 0;
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                boolean insideStroke = x >= bounds.x && x < bounds.x + bounds.width
                        && y >= bounds.y && y < bounds.y + bounds.height;
                if (insideStroke) continue;
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int br = r >> 5, bg = g >> 5, bb = b >> 5;
                int idx = (br << 6) | (bg << 3) | bb;
                buckets[idx]++;
                sums[idx * 3] += r;
                sums[idx * 3 + 1] += g;
                sums[idx * 3 + 2] += b;
                total++;
            }
        }
        if (total < 60) return false;
        int main = 0;
        for (int i = 1; i < buckets.length; i++) {
            if (buckets[i] > buckets[main]) main = i;
        }
        double dominant = buckets[main] / (double) total;
        if (dominant < 0.65) return false;
        int count = Math.max(1, buckets[main]);
        int mr = (int) (sums[main * 3] / count);
        int mg = (int) (sums[main * 3 + 1] / count);
        int mb = (int) (sums[main * 3 + 2] / count);
        double chroma = Math.max(mr, Math.max(mg, mb)) - Math.min(mr, Math.min(mg, mb));
        return chroma >= 30;
    }

    /** RGB → 色相桶（0-5 对应 0-180°，与 OpenCV hue 对齐）；非彩色返回 -1。 */
    private static int hueBin(int r, int g, int b, int max, int min) {
        if (max == min || max < 60) {
            return -1;
        }
        double d = max - min;
        double hueDeg;
        if (max == r) {
            hueDeg = 60 * (((double) (g - b) / d) % 6);
        } else if (max == g) {
            hueDeg = 60 * (((double) (b - r) / d) + 2);
        } else {
            hueDeg = 60 * (((double) (r - g) / d) + 4);
        }
        if (hueDeg < 0) {
            hueDeg += 360;
        }
        // OpenCV hue = deg/2 (0~179)，30° 一桶
        return (int) (hueDeg / 2) / 30;
    }

    private static boolean hasAny(boolean[] arr) {
        for (boolean v : arr) {
            if (v) {
                return true;
            }
        }
        return false;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
