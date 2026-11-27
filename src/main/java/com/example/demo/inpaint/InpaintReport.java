package com.example.demo.inpaint;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;

/**
 * 一次「先验收再画」的擦除执行结果（方案 3.2）。
 *
 * @param image       擦除后的图片（失败块已回贴原图像素）
 * @param skip        与擦除框一一对应：true 表示该块二次修复后仍超阈值，
 *                    已保留原文，调用方不得绘制译文
 * @param warnings    面向用户的告警（含 needsReview 标记）
 * @param retryCount  实际执行的二次修复次数
 * @param needsReview 需人工复核（擦除失败）的框列表
 */
public record InpaintReport(BufferedImage image, boolean[] skip, List<String> warnings,
                            int retryCount, List<Rectangle> needsReview) {

    /** @return 是否存在需要人工复核的擦除块 */
    public boolean hasNeedsReview() {
        return !needsReview.isEmpty();
    }
}
