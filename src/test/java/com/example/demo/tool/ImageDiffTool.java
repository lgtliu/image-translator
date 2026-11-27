package com.example.demo.tool;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 图片对比工具（阶段0 基线资产，供阶段5 回归使用）。
 *
 * <p>两种用法：</p>
 * <ol>
 *   <li><b>逐像素差异</b>：{@code ImageDiffTool diff a.png b.png [容差]}
 *       —— 统计两图差异像素占比，用于结果图与原图的快速比对；</li>
 *   <li><b>笔画保留率（方案 S5）</b>：{@code ImageDiffTool residual 原图.png 修复图.png x,y,w,h [x,y,w,h...]}
 *       —— 按方案 3.2 的 residualRatio 口径，在给定文本框内统计
 *       「修复后仍判为笔画的像素 / 修复前笔画像素」，验收阈值为 ≤0.35。</li>
 * </ol>
 *
 * <p>纯 Java 命令行工具，无第三方依赖；测试中也可直接调用静态方法。</p>
 */
public final class ImageDiffTool {

    private ImageDiffTool() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length < 3 || "residual".equals(args[0]) && args.length < 4) {
            System.err.println("用法1: ImageDiffTool diff <原图> <新图> [灰度容差(默认8)]");
            System.err.println("用法2: ImageDiffTool residual <修复前> <修复后> x,y,w,h [x,y,w,h...]");
            System.exit(2);
            return;
        }
        if ("diff".equals(args[0])) {
            int tolerance = args.length >= 4 ? Integer.parseInt(args[3]) : 8;
            BufferedImage a = ImageIO.read(new File(args[1]));
            BufferedImage b = ImageIO.read(new File(args[2]));
            double ratio = diffRatio(a, b, tolerance);
            System.out.printf("差异像素占比 %.4f%%（容差 %d 灰阶）%n", ratio * 100, tolerance);
        } else {
            BufferedImage before = ImageIO.read(new File(args[1]));
            BufferedImage after = ImageIO.read(new File(args[2]));
            List<Rectangle> boxes = new ArrayList<>();
            for (int i = 3; i < args.length; i++) {
                String[] p = args[i].split(",");
                boxes.add(new Rectangle(Integer.parseInt(p[0]), Integer.parseInt(p[1]),
                        Integer.parseInt(p[2]), Integer.parseInt(p[3])));
            }
            double ratio = residualRatio(before, after, boxes);
            System.out.printf("笔画保留率 %.3f（验收阈值 0.35，%s）%n",
                    ratio, ratio <= 0.35 ? "通过" : "不通过");
        }
    }

    /**
     * 逐像素差异占比：灰度差超过容差的像素数 / 总像素（步长 2 采样加速）。
     */
    public static double diffRatio(BufferedImage a, BufferedImage b, int tolerance) {
        if (a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) {
            throw new IllegalArgumentException("两图尺寸不一致");
        }
        long diff = 0;
        long total = 0;
        for (int y = 0; y < a.getHeight(); y += 2) {
            for (int x = 0; x < a.getWidth(); x += 2) {
                if (Math.abs(gray(a.getRGB(x, y)) - gray(b.getRGB(x, y))) > tolerance) {
                    diff++;
                }
                total++;
            }
        }
        return total == 0 ? 0 : (double) diff / total;
    }

    /**
     * 方案 3.2 的残影评分：只在给定文本框内统计，
     * 「修复后与局部底色差 ≥18 的像素」除以「修复前的同类像素」。
     *
     * @param before 修复前原图
     * @param after  修复后图片
     * @param boxes  文本框列表（同一底色按所有框的整体中位灰度估计）
     * @return [修复后笔画数 / 修复前笔画数]，无笔画时返回 0
     */
    public static double residualRatio(BufferedImage before, BufferedImage after,
                                       List<Rectangle> boxes) {
        int inkBefore = 0;
        int inkAfter = 0;
        for (Rectangle box : boxes) {
            int bg = medianGray(before, box);
            Rectangle area = box.intersection(new Rectangle(0, 0,
                    before.getWidth(), before.getHeight()));
            for (int y = area.y; y < area.y + area.height; y++) {
                for (int x = area.x; x < area.x + area.width; x++) {
                    if (Math.abs(gray(before.getRGB(x, y)) - bg) >= 18) {
                        inkBefore++;
                    }
                    if (Math.abs(gray(after.getRGB(x, y)) - bg) >= 18) {
                        inkAfter++;
                    }
                }
            }
        }
        return inkBefore == 0 ? 0 : (double) inkAfter / inkBefore;
    }

    /** 框内灰度中位数，作为局部底色估计（与 LamaInpaintService 同口径）。 */
    private static int medianGray(BufferedImage image, Rectangle area) {
        List<Integer> values = new ArrayList<>();
        int step = Math.max(2, Math.min(area.width, area.height) / 32);
        for (int y = area.y; y < area.y + area.height; y += step) {
            for (int x = area.x; x < area.x + area.width; x += step) {
                values.add(gray(image.getRGB(x, y)));
            }
        }
        if (values.isEmpty()) {
            return 128;
        }
        values.sort(Integer::compareTo);
        return values.get(values.size() / 2);
    }

    private static int gray(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF)
                + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }
}
