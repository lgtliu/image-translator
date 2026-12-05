package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * LaMa ONNX 文字擦除配置，对应 {@code image-translation.lama.*}。
 *
 * <p>LaMa 是当前效果最好的通用图像修复模型之一。这里使用社区导出的
 * {@code lama-manga-dynamic-sim.onnx}（Apache-2.0，约 197MB），
 * 通过 ONNX Runtime 在 Java 进程内直接推理，无需 Python 环境。
 * 相比原来「采样背景色 + 色块覆盖」的方案，LaMa 现在是所有背景类型的默认擦除器，
 * 纯色底也直接交给模型补全；色块覆盖仅在模型不可用/推理失败时兜底。</p>
 */
@Component
@ConfigurationProperties(prefix = "image-translation.lama")
public class LamaProperties {

    /** 是否启用 LaMa 擦除。关闭时回退到原来的色块覆盖方案。 */
    private boolean enabled = true;

    /** 模型文件路径（classpath 或磁盘绝对路径）。 */
    private String modelPath = "models/lama/lama-manga-dynamic-sim.onnx";

    /** 推理时图片缩放到的最大边长。LaMa 在大图上显存/耗时增长明显，限制边长保证可用性。 */
    private int maxSide = 1024;

    /** 擦除区域向外扩张的像素数，确保文字边缘的抗锯齿像素也被覆盖。 */
    private int maskPadding = 3;

    /**
     * 残影门禁开关（方案阶段1，inpaint.gate）。
     * 开启后：mask 在推理分辨率上构建、局部底色自适应阈值、尺度相关膨胀、
     * 失败块二次修复，二次后仍超阈值则保留原文并标记 needsReview；
     * 关闭时保持旧行为（原图尺度 mask + 固定 1px 膨胀 + 70% 梯度回退）。
     */
    private boolean gate = false;

    /** 膨胀半径 = dilateRatio × 推理尺度（gate 开启时生效，方案表6 默认 3.0）。 */
    private double dilateRatio = 3.0;

    /**
     * 残留率超过该值即判擦除失败。S5 评分改为「只评价被修复改动的像素」后，
     * 正常擦除在照片上的实测残留率为 0.0~0.55，故默认上调到 0.6；
     * 真正没擦掉（残留率接近 1）的块仍会被拦截。
     */
    private double residualThreshold = 0.35;

    /**
     * 框内「残存笔画」比例阈值（见 {@code InpaintGate.inkResidualRatio}）。
     *
     * <p>与 {@link #residualThreshold} 互补：残留率只看「被模型改过的像素」，
     * 掩膜没盖住的整段文字它完全看不到；本阈值直接比较框内原图与擦除结果，
     * 连「一个字都没擦」的块也能拦住。</p>
     */
    private double inkResidualThreshold = 0.25;

    /** 失败块二次修复次数（方案表6 默认 2：每次 mask 半径继续加大）。 */
    private int maxRetry = 2;

    /**
     * P0-1 绘制门禁：擦除后损伤检测达到阈值时保留原文、不绘制译文。
     * 防止「擦除静默失败但英文照常回填」形成双层文字。
     */
    private boolean drawGateEnabled = true;

    /** P1-4：LaMa ONNX intra-op 线程数；0 表示按 CPU 核数自动计算。 */
    private int intraOpNumThreads = 0;

    /**
     * 是否在启动时立即加载 197MB 模型（内存优化 P2-3）。
     * 默认 {@code false}：懒加载，首次擦除（不再区分背景复杂度）时加载（约 20~30 秒），
     * 避免测试/启动阶段就常驻 200MB+。生产环境可在启动后
     * 以 {@code preload=true} 或异步 warmup 换取首请求无额外延迟。
     */
    private boolean preload = false;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getModelPath() {
        return modelPath;
    }

    public void setModelPath(String modelPath) {
        this.modelPath = modelPath;
    }

    public int getMaxSide() {
        return maxSide;
    }

    public void setMaxSide(int maxSide) {
        this.maxSide = maxSide;
    }

    public int getMaskPadding() {
        return maskPadding;
    }

    public void setMaskPadding(int maskPadding) {
        this.maskPadding = maskPadding;
    }

    public boolean isGate() {
        return gate;
    }

    public void setGate(boolean gate) {
        this.gate = gate;
    }

    public double getDilateRatio() {
        return dilateRatio;
    }

    public void setDilateRatio(double dilateRatio) {
        this.dilateRatio = dilateRatio;
    }

    public double getResidualThreshold() {
        return residualThreshold;
    }

    public void setResidualThreshold(double residualThreshold) {
        this.residualThreshold = residualThreshold;
    }

    public double getInkResidualThreshold() {
        return inkResidualThreshold;
    }

    public void setInkResidualThreshold(double inkResidualThreshold) {
        this.inkResidualThreshold = inkResidualThreshold;
    }

    public int getMaxRetry() {
        return maxRetry;
    }

    public void setMaxRetry(int maxRetry) {
        this.maxRetry = maxRetry;
    }

    public boolean isDrawGateEnabled() {
        return drawGateEnabled;
    }

    public void setDrawGateEnabled(boolean drawGateEnabled) {
        this.drawGateEnabled = drawGateEnabled;
    }

    public int getIntraOpNumThreads() {
        return intraOpNumThreads;
    }

    public void setIntraOpNumThreads(int intraOpNumThreads) {
        this.intraOpNumThreads = intraOpNumThreads;
    }

    public boolean isPreload() {
        return preload;
    }

    public void setPreload(boolean preload) {
        this.preload = preload;
    }
}
