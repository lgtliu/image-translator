package com.example.demo.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 擦除区域残影质检（第一批 A4-3 残影质检门槛）。
 *
 * <p>测试方法要求「译文图解码后逐区域放大检查」，本类把这项人工检查固化为出图前的
 * 自动抽检：对每个擦除区域比较「框内」与「框外邻域」的灰度统计，识别两类可见修补痕迹：</p>
 * <ul>
 *   <li><b>平涂补丁</b>：框内平均梯度/标准差远低于周边纹理，说明木纹、渐变、布纹
 *       被填成了单一颜色；</li>
 *   <li><b>亮度断层</b>：框内与周边均值差异过大，边界处会形成明显色块。</li>
 * </ul>
 *
 * <p>检出结果只用于出图前告警与回归断言，不改变像素；真正的回退动作由
 * {@link ImageRenderService} 的笔画残影判定（A4-2）负责。两者共同构成
 * 「先回退明显残影、再抽检剩余修补痕迹」的双重门槛。</p>
 */
@Service
public class InpaintQualityAuditor {

    private static final Logger log = LoggerFactory.getLogger(InpaintQualityAuditor.class);

    /** 周边邻域带宽（像素）。 */
    private static final int RING = 5;

    /** 周边标准差低于该值视为平坦背景，不做平涂判定（平坦与平坦本来就该一致）。 */
    private static final double FLAT_BACKGROUND_STD = 6.0;

    /** 框内标准差低于周边该比例，判为「纹理被抹平」。 */
    private static final double FLAT_RATIO = 0.45;

    /** 框内与周边平均灰度差超过该值，判为「亮度断层」。 */
    private static final double MEAN_SHIFT = 10.0;

    /**
     * 质检结果。
     *
     * @param checked    实际检查的区域数
     * @param suspicious 判定为有明显修补痕迹的区域
     */
    public record Report(int checked, List<Rectangle> suspicious) {
        /** @return 是否存在需要人工复核的区域 */
        public boolean hasSuspicious() {
            return !suspicious.isEmpty();
        }
    }

    /**
     * 对擦除后的图片逐区域抽检。
     *
     * @param cleaned     已擦除原文、尚未绘制译文的图片
     * @param boxes       擦除区域（文本框）
     * @param imageBounds 图片边界
     * @return 质检报告
     */
    public Report audit(BufferedImage cleaned, List<Rectangle> boxes, Rectangle imageBounds) {
        List<Rectangle> suspicious = new ArrayList<>();
        int checked = 0;
        for (Rectangle raw : boxes) {
            Rectangle box = raw.intersection(imageBounds);
            if (box.width < 8 || box.height < 8) {
                continue;
            }
            checked++;
            if (looksLikePatch(cleaned, box, imageBounds)) {
                suspicious.add(box);
                log.warn("残影质检：擦除区域存在可见修补痕迹 {}", box);
            }
        }
        if (suspicious.isEmpty()) {
            log.info("残影质检通过：检查 {} 个擦除区域，无可见修补痕迹", checked);
        } else {
            log.warn("残影质检未通过：检查 {} 个擦除区域，{} 个需人工复核", checked, suspicious.size());
        }
        return new Report(checked, suspicious);
    }

    /**
     * 判断单个区域是否呈现「平涂补丁 / 亮度断层」。
     *
     * @param image       已擦除的图片
     * @param box         擦除区域
     * @param imageBounds 图片边界
     * @return true 表示该区域肉眼可能看出修补痕迹
     */
    boolean looksLikePatch(BufferedImage image, Rectangle box, Rectangle imageBounds) {
        // 框内取收缩后的内环，避开擦除边缘的抗锯齿过渡带
        int inset = Math.max(2, Math.min(box.width, box.height) / 6);
        Rectangle inner = new Rectangle(box.x + inset, box.y + inset,
                box.width - inset * 2, box.height - inset * 2).intersection(imageBounds);
        if (inner.width < 3 || inner.height < 3) {
            return false;
        }
        double[] inside = grayStats(image, inner, Math.max(2, Math.min(inner.width, inner.height) / 16));
        double[] outside = ringStats(image, box, imageBounds);
        if (outside == null || outside[1] < FLAT_BACKGROUND_STD) {
            // 周边本身平坦：即使框内平坦也看不出来
            return false;
        }
        boolean textureLost = inside[1] < outside[1] * FLAT_RATIO;
        boolean brightnessShift = Math.abs(inside[0] - outside[0]) > MEAN_SHIFT;
        return textureLost || brightnessShift;
    }

    /** 统计矩形区域内灰度均值与标准差；step 为采样步长。 */
    private double[] grayStats(BufferedImage image, Rectangle area, int step) {
        long sum = 0;
        long sumSq = 0;
        int count = 0;
        // P2-1：整行批量读取
        int[] row = new int[area.width];
        for (int y = area.y; y < area.y + area.height; y += step) {
            image.getRGB(area.x, y, area.width, 1, row, 0, area.width);
            for (int x = 0; x < area.width; x += step) {
                int gray = gray(row[x]);
                sum += gray;
                sumSq += (long) gray * gray;
                count++;
            }
        }
        if (count == 0) {
            return new double[]{0, 0};
        }
        double mean = (double) sum / count;
        double variance = (double) sumSq / count - mean * mean;
        return new double[]{mean, Math.sqrt(Math.max(0, variance))};
    }

    /**
     * 统计框外一圈带宽为 {@link #RING} 的邻域（不含框内）的灰度均值与标准差。
     *
     * @return 长度为 2 的数组 [均值, 标准差]；无有效样本时返回 null
     */
    private double[] ringStats(BufferedImage image, Rectangle box, Rectangle imageBounds) {
        Rectangle outer = new Rectangle(box.x - RING, box.y - RING,
                box.width + RING * 2, box.height + RING * 2).intersection(imageBounds);
        long sum = 0;
        long sumSq = 0;
        int count = 0;
        int step = 2;
        // P2-1：整行批量读取
        int[] row = new int[outer.width];
        for (int y = outer.y; y < outer.y + outer.height; y++) {
            image.getRGB(outer.x, y, outer.width, 1, row, 0, outer.width);
            for (int x = 0; x < outer.width; x++) {
                boolean inBox = outer.x + x >= box.x && outer.x + x < box.x + box.width
                        && y >= box.y && y < box.y + box.height;
                if (inBox || x % step != 0) {
                    continue;
                }
                int gray = gray(row[x]);
                sum += gray;
                sumSq += (long) gray * gray;
                count++;
            }
        }
        if (count == 0) {
            return null;
        }
        double mean = (double) sum / count;
        double variance = (double) sumSq / count - mean * mean;
        return new double[]{mean, Math.sqrt(Math.max(0, variance))};
    }

    private int gray(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }
}
