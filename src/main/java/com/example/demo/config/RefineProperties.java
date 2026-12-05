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

    /**
     * 「调和 + LaMa」软融合的面积上限（像素²）。
     *
     * <p>软融合用调和解（Laplace 边界插值）覆盖「局部方差低」的像素，在墙面、渐变底上
     * 效果最好；但大块标题压在照片/散景上时，插值解是一整片边界色，叠上去就是一块
     * 肉眼可见的浅色雾斑（详情-1 标题右侧、详情-5 天花板区域）。超过该面积一律只保留
     * LaMa 重建 + harmonize 色调对齐，不叠调和层。</p>
     */
    private int harmonicBlendMaxArea = 18000;

    /** 软融合允许的边界粗糙度上限：环带外侧纹理像素占比更高说明压着人物/头发，禁止插值覆盖 */
    private double harmonicBlendMaxRoughness = 0.25;

    /**
     * P1-4：单个擦除框的 LaMa 推理预算（毫秒）。超时后不再继续窗口推理，
     * 直接回退到几何填充；0 或负数表示不启用超时。
     */
    private int lamaTimeoutMs = 5000;

    /** 原生推理窗口边长（模型动态尺寸，512 与训练分辨率一致） */
    private int windowSize = 512;

    /** 宽/高超过窗口时的滑窗步长（越小重叠越多，接缝越不可见） */
    private int windowStride = 384;

    /** 环带色差平面拟合调和（消除淡字影的决定性一步） */
    private boolean harmonize = true;

    /**
     * 笔画掩膜背景取样方式：{@code ring}=只用框外 6px 环带中位色（v9 旧行为）；
     * {@code auto}=环带与框内中位色二选一，取「框内像素中位距离更小」的那个。
     *
     * <p>白字压在树林/山石这类高纹理照片上时，环带常取到框外的亮天空，
     * 框内深色树林相对亮背景全部超阈值，掩膜会糊成一整块矩形。
     * 改用框内中位色可把大片背景拉回 0 距离，只留白字。</p>
     */
    private String maskBg = "ring";

    /**
     * 硬阈值下限（0=沿用 Otsu，不额外抬高）。取值 0~1，表示距离场归一化后的百分比。
     *
     * <p>0.55 时约等于只保留离背景最远的前 45% 像素作为笔画种子，
     * 可避免高纹理背景里成片的树叶高光被并入掩膜；边缘/辉光再由 3px 软带补回。</p>
     */
    private double maskThresholdRatio = 0.0;

    /** 掩膜连通域清理：删除面积/跨度明显大于单个字形的整块背景斑 */
    private boolean maskDropLargeComponents = false;

    /** 笔画掩膜第一级外扩（吃掉白字内圈辉光），默认 9 */
    private int maskGlow1 = 9;

    /** 笔画掩膜第二级外扩（吃掉 JPEG 振铃），默认 5 */
    private int maskGlow2 = 5;

    /**
     * 墨色相似度上限（Lab ΔE，0=关闭）。开启后只保留「颜色接近框内最远 2% 像素中位色」的像素，
     * 用于把白字从黄绿树林、彩色山石里分离出来——背景纹理再亮，色相也和字不同。
     */
    private double maskInkDelta = 0.0;

    /** 实景照片专用笔画掩膜：只对「面积够大 + 环带纹理够杂」的框启用 */
    private boolean maskPhotoEnabled = false;

    /** 启用实景掩膜的环带 Lab 标准差下限（渐变底通常 <8，树林/山石 15~35） */
    private double maskPhotoSpread = 20.5;

    /** 启用实景掩膜的框面积下限（像素²），避免影响徽章/logo 小框 */
    private int maskPhotoMinArea = 3000;

    /** 启用实景掩膜的框高下限：矮标签/徽章继续走 v9，避免把已经干净的小字改坏 */
    private int maskPhotoMinHeight = 100;

    /** 实景模式最终外扩半径：白字常带 3~6px 深色投影，必须一起盖掉，否则擦完留字影 */
    private int maskPhotoGrow = 6;

    /**
     * P0-2：彩色实心板/胶囊标题条的横向插值填充。
     *
     * <p>仅在矮框、高色度、左右环带色差小的条件下启用，避免把照片纹理抹成色板。</p>
     */
    private boolean plateFillEnabled = true;

    /** 启用 plateFill 的最大框高（像素）。 */
    private int plateFillMaxHeight = 90;

    /** 启用 plateFill 的最小环带色度（max-min）。 */
    private double plateFillMinChroma = 40;

    /** 启用 plateFill 的左右环带中位色差上限。 */
    private double plateFillMaxColorDiff = 30;

    /** 颗粒匹配：把环带的高频噪声注入擦除区，避免「过于干净」的塑料感 */
    private boolean grain = true;

    /**
     * 补全 OCR 漏检半行（2026-11-28）。
     *
     * <p>胶囊标签里「油门/左右遥控杆」常被 OCR 只识别成「遥控杆」，漏掉的半行
     * 原样留在底图上。开启后在擦除阶段检测框外相邻的稀疏高亮笔画带，自动扩展
     * 擦除框覆盖它。只影响擦除框，不影响绘制框；关闭后行为与修复前完全一致。</p>
     */
    private boolean missedLineExpandEnabled = true;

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
    public int getHarmonicBlendMaxArea() { return harmonicBlendMaxArea; }
    public void setHarmonicBlendMaxArea(int v) { this.harmonicBlendMaxArea = v; }
    public double getHarmonicBlendMaxRoughness() { return harmonicBlendMaxRoughness; }
    public void setHarmonicBlendMaxRoughness(double v) { this.harmonicBlendMaxRoughness = v; }
    public int getLamaTimeoutMs() { return lamaTimeoutMs; }
    public void setLamaTimeoutMs(int v) { this.lamaTimeoutMs = v; }
    public int getWindowSize() { return windowSize; }
    public void setWindowSize(int v) { this.windowSize = v; }
    public int getWindowStride() { return windowStride; }
    public void setWindowStride(int v) { this.windowStride = v; }
    public boolean isHarmonize() { return harmonize; }
    public void setHarmonize(boolean v) { this.harmonize = v; }
    public String getMaskBg() { return maskBg; }
    public void setMaskBg(String v) { this.maskBg = v; }
    public double getMaskThresholdRatio() { return maskThresholdRatio; }
    public void setMaskThresholdRatio(double v) { this.maskThresholdRatio = v; }
    public boolean isMaskDropLargeComponents() { return maskDropLargeComponents; }
    public void setMaskDropLargeComponents(boolean v) { this.maskDropLargeComponents = v; }
    public int getMaskGlow1() { return maskGlow1; }
    public void setMaskGlow1(int v) { this.maskGlow1 = v; }
    public int getMaskGlow2() { return maskGlow2; }
    public void setMaskGlow2(int v) { this.maskGlow2 = v; }
    public double getMaskInkDelta() { return maskInkDelta; }
    public void setMaskInkDelta(double v) { this.maskInkDelta = v; }
    public boolean isMaskPhotoEnabled() { return maskPhotoEnabled; }
    public void setMaskPhotoEnabled(boolean v) { this.maskPhotoEnabled = v; }
    public double getMaskPhotoSpread() { return maskPhotoSpread; }
    public void setMaskPhotoSpread(double v) { this.maskPhotoSpread = v; }
    public int getMaskPhotoMinArea() { return maskPhotoMinArea; }
    public void setMaskPhotoMinArea(int v) { this.maskPhotoMinArea = v; }
    public int getMaskPhotoMinHeight() { return maskPhotoMinHeight; }
    public void setMaskPhotoMinHeight(int v) { this.maskPhotoMinHeight = v; }
    public int getMaskPhotoGrow() { return maskPhotoGrow; }
    public void setMaskPhotoGrow(int v) { this.maskPhotoGrow = v; }

    public boolean isPlateFillEnabled() { return plateFillEnabled; }
    public void setPlateFillEnabled(boolean v) { this.plateFillEnabled = v; }
    public int getPlateFillMaxHeight() { return plateFillMaxHeight; }
    public void setPlateFillMaxHeight(int v) { this.plateFillMaxHeight = v; }
    public double getPlateFillMinChroma() { return plateFillMinChroma; }
    public void setPlateFillMinChroma(double v) { this.plateFillMinChroma = v; }
    public double getPlateFillMaxColorDiff() { return plateFillMaxColorDiff; }
    public void setPlateFillMaxColorDiff(double v) { this.plateFillMaxColorDiff = v; }

    public boolean isGrain() { return grain; }
    public void setGrain(boolean v) { this.grain = v; }
    public boolean isMissedLineExpandEnabled() { return missedLineExpandEnabled; }
    public void setMissedLineExpandEnabled(boolean v) { this.missedLineExpandEnabled = v; }
    public boolean isVerbose() { return verbose; }
    public void setVerbose(boolean v) { this.verbose = v; }
}
