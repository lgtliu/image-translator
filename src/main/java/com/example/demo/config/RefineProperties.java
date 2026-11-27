package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 无损擦除（refine）算法参数。
 *
 * <p>这些取值来自对 8 张 1254×1254 电商详情图的实拍对比调优，
 * 改任意一项前务必先跑 {@code RefineBatchCli} 做同图回归：</p>
 * <ul>
 *   <li>{@code maskGrow=7}：笔画掩膜外扩 7px。3px 会残留 JPEG 光晕导致模型重建出淡字影；
 *       12px 会啃进头发/商品边缘造成竖向缺口。</li>
 *   <li>{@code flatMaxHeight=72}：行高不超过该值的纯色块（徽章/胶囊/马克杯）走主色簇平面填充，
 *       比模型修补更完美且零耗。</li>
 *   <li>{@code smoothRingStd=11}：环带标准差低于该值判定为「光滑背景」，改用调和填充，
 *       可以彻底消除 LaMa 在平坦墙面/渐变底上留下的字形亮斑。</li>
 * </ul>
 */
@Component
@ConfigurationProperties(prefix = "image-translation.refine")
public class RefineProperties {

    /** 总开关：关闭后回退到原有 LamaInpaintService.inpaint(...) 路径 */
    private boolean enabled = true;

    /** 笔画掩膜外扩像素 */
    private int maskGrow = 7;

    /** 纯色块路径的行高上限 */
    private int flatMaxHeight = 72;

    /**
     * 纯色块/色带路径的面积上限（像素²）。
     * 大块标题即使环带看着干净，底下也可能压着窗纱折痕、发丝这类结构，
     * 平面填充会把结构整片抹成一块色板——超过这个面积一律不走近似填充。
     */
    private int maxFlatArea = 40000;

    /** 光滑背景判定阈值（环带 RGB 标准差均值） */
    private double smoothRingStd = 6.5;

    /** 原生推理窗口边长（模型动态尺寸，512 与训练分辨率一致） */
    private int windowSize = 512;

    /** 宽/高超过窗口时的滑窗步长（越小重叠越多，接缝越不可见） */
    private int windowStride = 384;

    /** 环带色差平面拟合调和（消除淡字影的决定性一步） */
    private boolean harmonize = true;

    /** 颗粒匹配：把环带的高频噪声注入擦除区，避免「过于干净」的塑料感 */
    private boolean grain = true;

    /** 每行擦除后写日志（含所选策略），批量排查时打开 */
    private boolean verbose = false;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean v) { this.enabled = v; }
    public int getMaskGrow() { return maskGrow; }
    public void setMaskGrow(int v) { this.maskGrow = v; }
    public int getMaxFlatArea() { return maxFlatArea; }
    public void setMaxFlatArea(int v) { this.maxFlatArea = v; }
    public int getFlatMaxHeight() { return flatMaxHeight; }
    public void setFlatMaxHeight(int v) { this.flatMaxHeight = v; }
    public double getSmoothRingStd() { return smoothRingStd; }
    public void setSmoothRingStd(double v) { this.smoothRingStd = v; }
    public int getWindowSize() { return windowSize; }
    public void setWindowSize(int v) { this.windowSize = v; }
    public int getWindowStride() { return windowStride; }
    public void setWindowStride(int v) { this.windowStride = v; }
    public boolean isHarmonize() { return harmonize; }
    public void setHarmonize(boolean v) { this.harmonize = v; }
    public boolean isGrain() { return grain; }
    public void setGrain(boolean v) { this.grain = v; }
    public boolean isVerbose() { return verbose; }
    public void setVerbose(boolean v) { this.verbose = v; }
}
