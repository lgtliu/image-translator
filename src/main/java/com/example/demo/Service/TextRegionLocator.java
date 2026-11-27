package com.example.demo.service;

import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 基于图像像素分析的文本行定位器。
 *
 * <p><b>存在的理由：</b>百度通用文字识别（general_basic）接口识别准确、
 * 原生支持中文，但「基础版」不返回每个词/行的坐标；而带坐标的 general 接口
 * 在账号中未开通权限。为了既用百度的识别能力，又能在原图上擦除并回写译文，
 * 需要一个独立的定位手段。</p>
 *
 * <p><b>算法（水平投影法）：</b></p>
 * <ol>
 *   <li>把图片转成灰度，用 Otsu 思想的自适应阈值二值化（这里用简化的双峰估计）；</li>
 *   <li>对每一行统计「暗像素」数量，得到水平投影数组；</li>
 *   <li>投影值超过阈值的连续区间即为一个候选文本行，得到其上下边界；</li>
 *   <li>在每个候选行带内再做垂直投影，找出水平方向上有内容的区间，得到左右边界；</li>
 *   <li>按行号排序输出矩形列表，与百度返回的文本行顺序对齐。</li>
 * </ol>
 *
 * <p>这是启发式方法，对「深色文字 + 浅色背景」的截图/海报效果很好；
 * 复杂照片背景可能不准。定位结果只用于决定擦除/绘制区域，不影响识别文本本身。</p>
 */
@Service
public class TextRegionLocator {

    /** 投影阈值相对行宽的系数：暗像素占比超过该值才认为这一行有文字。 */
    private static final double ROW_THRESHOLD_RATIO = 0.005;
    /** 列投影阈值：暗像素占比超过该值认为该列有文字。 */
    private static final double COL_THRESHOLD_RATIO = 0.10;
    /** 合并相邻行时允许的最大间隔（像素），太大会把两段文字黏在一起。 */
    private static final int ROW_GAP = 4;
    /** 小于该高度的区间视为噪声。 */
    private static final int MIN_HEIGHT = 6;

    /**
     * 从图片中定位文本行区域。
     *
     * @param image 原图
     * @param expected 期望返回的行数（即 OCR 识别出的文本行数）；
     *                 当定位到的区域数多于它时，会按面积取最大的前 expected 个
     * @return 按从上到下排序的矩形列表
     */
    public List<Rectangle> locate(BufferedImage image, int expected) {
        int w = image.getWidth();
        int h = image.getHeight();
        if (w == 0 || h == 0) {
            return List.of();
        }

        // 第 1 步：灰度化 + 自适应阈值二值化
        int[] gray = new int[w * h];
        long sum = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = image.getRGB(x, y);
                int g = (int) (0.299 * ((rgb >> 16) & 0xFF)
                        + 0.587 * ((rgb >> 8) & 0xFF)
                        + 0.114 * (rgb & 0xFF));
                gray[y * w + x] = g;
                sum += g;
            }
        }
        int mean = (int) (sum / gray.length);
        // 取均值与理论黑色之间偏中的位置作为阈值，对浅底深字比较鲁棒
        int threshold = Math.max(30, Math.min(200, (int) (mean * 0.72)));

        // 第 2 步：水平投影，找出文本行带
        int[] rowDark = new int[h];
        for (int y = 0; y < h; y++) {
            int count = 0;
            for (int x = 0; x < w; x++) {
                if (gray[y * w + x] < threshold) count++;
            }
            rowDark[y] = count;
        }
        int rowThreshold = Math.max(1, (int) (w * ROW_THRESHOLD_RATIO));
        List<int[]> rowBands = findBands(rowDark, rowThreshold, ROW_GAP, MIN_HEIGHT);

        // 第 3 步：对每个行带做垂直投影，找出左右边界
        List<Rectangle> regions = new ArrayList<>();
        for (int[] band : rowBands) {
            int y0 = band[0];
            int y1 = band[1];
            int[] colDark = new int[w];
            for (int y = y0; y <= y1; y++) {
                for (int x = 0; x < w; x++) {
                    if (gray[y * w + x] < threshold) colDark[x]++;
                }
            }
            int bandHeight = y1 - y0 + 1;
            int colThreshold = Math.max(1, (int) (bandHeight * COL_THRESHOLD_RATIO));
            List<int[]> colBands = findBands(colDark, colThreshold, 3, 1);
            int left = w - 1;
            int right = 0;
            for (int[] cb : colBands) {
                left = Math.min(left, cb[0]);
                right = Math.max(right, cb[1]);
            }
            if (left <= right && right - left >= 2) {
                // 上下各留 1 像素余量，避免贴到字的边缘
                int top = Math.max(0, y0 - 1);
                int bottom = Math.min(h - 1, y1 + 1);
                regions.add(new Rectangle(left, top, right - left + 1, bottom - top + 1));
            }
        }

        // 第 4 步：若定位到太多碎块，只保留面积最大的 expected 个，并按位置排序
        if (expected > 0 && regions.size() > expected) {
            List<Rectangle> top = new ArrayList<>(regions);
            top.sort((a, b) -> Integer.compare(b.width * b.height, a.width * a.height));
            regions = new ArrayList<>(top.subList(0, expected));
        }
        regions.sort((a, b) -> a.y != b.y ? Integer.compare(a.y, b.y) : Integer.compare(a.x, b.x));
        return regions;
    }

    /**
     * 从一维投影数组中找出连续超阈值的区间。
     *
     * @param projection 投影数组
     * @param threshold  判定阈值
     * @param gap        允许合并的间隔
     * @param minLength  区间最小长度
     * @return 区间列表，每项为 [start, end]（含端点）
     */
    private List<int[]> findBands(int[] projection, int threshold, int gap, int minLength) {
        List<int[]> bands = new ArrayList<>();
        int start = -1;
        int lastAbove = -1;
        for (int i = 0; i < projection.length; i++) {
            if (projection[i] >= threshold) {
                if (start < 0) start = i;
                lastAbove = i;
            } else if (start >= 0 && i - lastAbove > gap) {
                // 连续 gap 个像素都低于阈值，认为当前区间结束
                if (lastAbove - start + 1 >= minLength) {
                    bands.add(new int[]{start, lastAbove});
                }
                start = -1;
            }
        }
        if (start >= 0 && lastAbove - start + 1 >= minLength) {
            bands.add(new int[]{start, lastAbove});
        }
        return bands;
    }
}
