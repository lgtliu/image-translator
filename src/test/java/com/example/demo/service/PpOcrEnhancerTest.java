package com.example.demo.service;

import com.example.demo.config.PpOcrProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Point;
import org.opencv.core.Scalar;
import org.opencv.imgproc.Imgproc;
import org.junit.jupiter.api.Assumptions;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 识别裁剪增强器的单测（第二批精度优化）。
 *
 * <p>不依赖 ONNX 模型：只验证「切段位置、内边距、文本拼接」这三件纯几何/文本逻辑。
 * 需要 OpenCV 原生库，缺失时跳过。</p>
 */
class PpOcrEnhancerTest {

    private static boolean openCvReady;

    @BeforeAll
    static void loadOpenCv() {
        try {
            nu.pattern.OpenCV.loadLocally();
            openCvReady = true;
        } catch (Throwable e) {
            openCvReady = false;
        }
    }

    @Test
    @DisplayName("超长行按墨迹低谷分段：分段数受宽高比约束，切点落在空白列")
    void chunkWideCrop() {
        Assumptions.assumeTrue(openCvReady, "OpenCV 原生库不可用，跳过");
        PpOcrProperties properties = new PpOcrProperties();
        properties.setRecMaxAspect(16f);
        properties.setRecPadRatio(0.06f);
        PpOcrEnhancer enhancer = new PpOcrEnhancer(properties);

        // 1200×40 的「长行」：白色底 + 周期性黑色竖条，模拟字块与字间空白
        Mat crop = new Mat(40, 1200, CvType.CV_8UC3, new Scalar(255, 255, 255));
        for (int x = 60; x < 1200; x += 100) {
            Imgproc.line(crop, new Point(x, 8), new Point(x, 32), new Scalar(0, 0, 0), 3);
        }
        List<Mat> parts = enhancer.prepare(crop);
        try {
            assertTrue(parts.size() >= 2, "1200×40 的行超过 16:1，应被切段");
            for (Mat part : parts) {
                assertFalse(part.empty(), "分段裁剪不得为空");
                // 每段宽度（含复制边框内边距）不超过 16 倍行高 + 边距余量
                assertTrue(part.cols() <= 40 * 16 * 1.3, "分段宽度超出上限：" + part.cols());
            }
        } finally {
            for (Mat part : parts) {
                part.release();
            }
            crop.release();
        }
    }

    @Test
    @DisplayName("常规行不切段，只加复制边框内边距")
    void normalCropKeepsSinglePiece() {
        Assumptions.assumeTrue(openCvReady, "OpenCV 原生库不可用，跳过");
        PpOcrProperties properties = new PpOcrProperties();
        properties.setRecMaxAspect(16f);
        properties.setRecPadRatio(0.06f);
        PpOcrEnhancer enhancer = new PpOcrEnhancer(properties);

        Mat crop = new Mat(40, 300, CvType.CV_8UC3, new Scalar(255, 255, 255));
        List<Mat> parts = enhancer.prepare(crop);
        try {
            assertEquals(1, parts.size());
            assertTrue(parts.get(0).cols() > crop.cols(), "应加上左右内边距");
            assertTrue(parts.get(0).rows() > crop.rows(), "应加上上下内边距");
        } finally {
            for (Mat part : parts) {
                part.release();
            }
            crop.release();
        }
    }

    @Test
    @DisplayName("关闭增强时退回原始裁剪尺寸")
    void disabledReturnsOriginalSize() {
        Assumptions.assumeTrue(openCvReady, "OpenCV 原生库不可用，跳过");
        PpOcrProperties properties = new PpOcrProperties();
        properties.setRecEnhanceEnabled(false);
        PpOcrEnhancer enhancer = new PpOcrEnhancer(properties);

        Mat crop = new Mat(40, 1200, CvType.CV_8UC3, new Scalar(255, 255, 255));
        List<Mat> parts = enhancer.prepare(crop);
        try {
            assertEquals(1, parts.size());
            assertEquals(1200, parts.get(0).cols());
            assertEquals(40, parts.get(0).rows());
        } finally {
            for (Mat part : parts) {
                part.release();
            }
            crop.release();
        }
    }

    @Test
    @DisplayName("分段文本拼接：字母两侧补空格，数字与中文直连")
    void joinChunkTextsSpacing() {
        assertEquals("New Start", PpOcrEnhancer.joinChunkTexts(List.of("New", "Start")));
        assertEquals("凌云飞剑", PpOcrEnhancer.joinChunkTexts(List.of("凌云", "飞剑")));
        assertEquals("No: ALGY250318192552178721",
                PpOcrEnhancer.joinChunkTexts(List.of("No: ALGY2503181925", "52178721")));
    }
}
