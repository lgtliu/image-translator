package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 本地 PP-OCRv6（mica-ppocr-core）配置，对应 {@code image-translation.ppocr.*}。
 *
 * <p>mica-ppocr-core 是纯 ONNX Runtime 推理的 Java 实现，零 Python/PaddlePaddle 依赖，
 * 模型随仓库入库。本项目内置了 tiny 档模型（det 1.7MB + rec 4.3MB + 字符表），
 * 兼顾速度与精度，且识别结果自带四边形坐标，可直接用于译文回写。</p>
 *
 * <p><b>2026-11-25 第一批修复新增的调参项：</b>为提升主图-2 类彩色大字标题的召回，
 * 检测阈值、扩框比例、多尺度识别均改为可配置，便于按样本回归调优，而不必改代码。</p>
 */
@Component
@ConfigurationProperties(prefix = "image-translation.ppocr")
public class PpOcrProperties {

    /** 是否启用本地 PP-OCR。 */
    private boolean enabled = true;

    /** 检测模型路径（classpath 或文件路径）。 */
    private String detModelPath = "models/ppocr-v6/tiny/det.onnx";

    /** 识别模型路径（classpath 或文件路径）。 */
    private String recModelPath = "models/ppocr-v6/tiny/rec.onnx";

    /** 字符表路径。 */
    private String recCharDictPath = "models/ppocr-v6/tiny/dict.txt";

    /** ONNX 算子内并行线程数，0 表示让 ONNX Runtime 自动决定。 */
    private int intraOpNumThreads = 2;

    // ================= 检测召回相关（P0-01） =================

    /** 检测短边限制；limitType=min 时短边不足该值的图片会被放大后再检测。 */
    private int detLimitSideLen = 960;

    /** 检测限制类型：min（放大短边）或 max（压缩长边）。 */
    private String detLimitType = "min";

    /** 检测输入最大边长，防止放大后爆内存。 */
    private int detMaxSideLimit = 4000;

    /** DB 概率图二值化阈值，越低召回越高、误检也越多。 */
    private float detThresh = 0.2f;

    /** DB 检测框置信度门槛，越低召回越高。 */
    private float detBoxThresh = 0.4f;

    /** 检测框外扩比例，越大越能完整覆盖彩色大字与描边字。 */
    private float detUnclipRatio = 1.8f;

    /**
     * 多尺度识别比例，逗号分隔，如 {@code 1.0,1.5}。
     * 每个比例都会独立跑一遍完整的检测+识别，再按坐标合并去重，
     * 用于补回单一尺度下漏掉的大字标题/反白徽标。设为 {@code 1.0} 即关闭多尺度。
     */
    private String upscaleScales = "1.0,1.5";

    // ================= 识别结果整理（P1-01 / P1-02 / P0-02） =================

    /** 识别置信度下限，低于该值的行直接丢弃，不进入翻译与回写（幻觉过滤第一道）。 */
    private float recMinScore = 0.45f;

    /** 同视觉行合并：允许的最大水平间隙 = 该系数 × 较小框高；0 表示不合并。 */
    private float mergeLineGapRatio = 0.3f;

    /** 同视觉行合并：两框垂直中心差上限 = 该系数 × 较大框高。 */
    private float mergeVerticalCenterRatio = 0.35f;

    /** 同视觉行合并：两框高度差上限（相对较大框高），超过视为不同层级元素，不合并。 */
    private float mergeHeightDiffRatio = 0.3f;

    /** 幻觉过滤第二道：框内平均梯度能量低于该值视为「没有真实笔画」，直接丢弃。0 表示关闭。 */
    private double minBoxGradient = 6.0;

    // ================= 识别精度增强（第二批：裁剪 → 识别 → 复核） =================

    /**
     * 裁剪增强总开关。开启后：裁剪四周复制边框内边距、超长行分段识别、
     * 低置信行用增强变体重试。关闭时完全退回旧行为，便于回归对照。
     */
    private boolean recEnhanceEnabled = true;

    /** 裁剪四周复制边框内边距，相对裁剪高度的比例；0 表示不加内边距。 */
    private float recPadRatio = 0.06f;

    /** 单段裁剪允许的最大宽高比；超过时按墨迹低谷切段，识别后按阅读顺序拼接。0 表示不分段。 */
    private float recMaxAspect = 16f;

    /** 低置信重试阈值：识别分数低于该值的行用增强变体再识别一次；0 表示关闭重试。 */
    private float recRetryScore = 0.85f;

    /** 每张图（每个尺度）最多重试的行数，控制最坏情况耗时。 */
    private int recRetryMax = 10;

    /** 重试结果被采纳所需的最小分数增益，避免变体把正确文本换成另一种猜测。 */
    private float recRetryMinGain = 0.03f;

    /** 重试结果不得丢失原文中的数字/CJK 字符，避免编号、证书姓名被"更自信"的猜测替换。 */
    private boolean recRetryPreserveStructure = true;

    // ================= 大图分块检测（可选，第三批） =================

    /** 小字增强总开关：开启后按 {@link #detTileMode} 选择策略。 */
    private boolean detTileEnabled = true;

    /** 增强策略：{@code adaptive}（只重识别小字区域，默认）或 {@code grid}（整图重叠切块）。 */
    private String detTileMode = "adaptive";

    /** grid 模式触发分块的长边像素阈值。 */
    private int detTileLongSide = 2000;

    /** grid 模式相邻块的重叠比例，避免文字正好落在切缝上。 */
    private float detTileOverlap = 0.12f;

    /** adaptive 模式：框高不超过该值的行视为小字，做局部放大重识别。 */
    private int detSmallTextHeight = 20;

    /** adaptive 模式每次最多处理的区域数，控制最坏耗时。 */
    private int detSmallTextMaxRegions = 2;

    /** adaptive 模式局部放大倍数。 */
    private float detSmallTextScale = 2.0f;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getDetModelPath() {
        return detModelPath;
    }

    public void setDetModelPath(String detModelPath) {
        this.detModelPath = detModelPath;
    }

    public String getRecModelPath() {
        return recModelPath;
    }

    public void setRecModelPath(String recModelPath) {
        this.recModelPath = recModelPath;
    }

    public String getRecCharDictPath() {
        return recCharDictPath;
    }

    public void setRecCharDictPath(String recCharDictPath) {
        this.recCharDictPath = recCharDictPath;
    }

    public int getIntraOpNumThreads() {
        return intraOpNumThreads;
    }

    public void setIntraOpNumThreads(int intraOpNumThreads) {
        this.intraOpNumThreads = intraOpNumThreads;
    }

    public int getDetLimitSideLen() {
        return detLimitSideLen;
    }

    public void setDetLimitSideLen(int detLimitSideLen) {
        this.detLimitSideLen = detLimitSideLen;
    }

    public String getDetLimitType() {
        return detLimitType;
    }

    public void setDetLimitType(String detLimitType) {
        this.detLimitType = detLimitType;
    }

    public int getDetMaxSideLimit() {
        return detMaxSideLimit;
    }

    public void setDetMaxSideLimit(int detMaxSideLimit) {
        this.detMaxSideLimit = detMaxSideLimit;
    }

    public float getDetThresh() {
        return detThresh;
    }

    public void setDetThresh(float detThresh) {
        this.detThresh = detThresh;
    }

    public float getDetBoxThresh() {
        return detBoxThresh;
    }

    public void setDetBoxThresh(float detBoxThresh) {
        this.detBoxThresh = detBoxThresh;
    }

    public float getDetUnclipRatio() {
        return detUnclipRatio;
    }

    public void setDetUnclipRatio(float detUnclipRatio) {
        this.detUnclipRatio = detUnclipRatio;
    }

    public String getUpscaleScales() {
        return upscaleScales;
    }

    public void setUpscaleScales(String upscaleScales) {
        this.upscaleScales = upscaleScales;
    }

    public float getRecMinScore() {
        return recMinScore;
    }

    public void setRecMinScore(float recMinScore) {
        this.recMinScore = recMinScore;
    }

    public float getMergeLineGapRatio() {
        return mergeLineGapRatio;
    }

    public void setMergeLineGapRatio(float mergeLineGapRatio) {
        this.mergeLineGapRatio = mergeLineGapRatio;
    }

    public float getMergeVerticalCenterRatio() {
        return mergeVerticalCenterRatio;
    }

    public void setMergeVerticalCenterRatio(float mergeVerticalCenterRatio) {
        this.mergeVerticalCenterRatio = mergeVerticalCenterRatio;
    }

    public float getMergeHeightDiffRatio() {
        return mergeHeightDiffRatio;
    }

    public void setMergeHeightDiffRatio(float mergeHeightDiffRatio) {
        this.mergeHeightDiffRatio = mergeHeightDiffRatio;
    }

    public double getMinBoxGradient() {
        return minBoxGradient;
    }

    public void setMinBoxGradient(double minBoxGradient) {
        this.minBoxGradient = minBoxGradient;
    }

    public boolean isRecEnhanceEnabled() {
        return recEnhanceEnabled;
    }

    public void setRecEnhanceEnabled(boolean recEnhanceEnabled) {
        this.recEnhanceEnabled = recEnhanceEnabled;
    }

    public float getRecPadRatio() {
        return recPadRatio;
    }

    public void setRecPadRatio(float recPadRatio) {
        this.recPadRatio = recPadRatio;
    }

    public float getRecMaxAspect() {
        return recMaxAspect;
    }

    public void setRecMaxAspect(float recMaxAspect) {
        this.recMaxAspect = recMaxAspect;
    }

    public float getRecRetryScore() {
        return recRetryScore;
    }

    public void setRecRetryScore(float recRetryScore) {
        this.recRetryScore = recRetryScore;
    }

    public int getRecRetryMax() {
        return recRetryMax;
    }

    public void setRecRetryMax(int recRetryMax) {
        this.recRetryMax = recRetryMax;
    }

    public float getRecRetryMinGain() {
        return recRetryMinGain;
    }

    public void setRecRetryMinGain(float recRetryMinGain) {
        this.recRetryMinGain = recRetryMinGain;
    }

    public boolean isRecRetryPreserveStructure() {
        return recRetryPreserveStructure;
    }

    public void setRecRetryPreserveStructure(boolean recRetryPreserveStructure) {
        this.recRetryPreserveStructure = recRetryPreserveStructure;
    }

    public boolean isDetTileEnabled() {
        return detTileEnabled;
    }

    public void setDetTileEnabled(boolean detTileEnabled) {
        this.detTileEnabled = detTileEnabled;
    }

    public String getDetTileMode() {
        return detTileMode;
    }

    public void setDetTileMode(String detTileMode) {
        this.detTileMode = detTileMode;
    }

    public int getDetSmallTextHeight() {
        return detSmallTextHeight;
    }

    public void setDetSmallTextHeight(int detSmallTextHeight) {
        this.detSmallTextHeight = detSmallTextHeight;
    }

    public int getDetSmallTextMaxRegions() {
        return detSmallTextMaxRegions;
    }

    public void setDetSmallTextMaxRegions(int detSmallTextMaxRegions) {
        this.detSmallTextMaxRegions = detSmallTextMaxRegions;
    }

    public float getDetSmallTextScale() {
        return detSmallTextScale;
    }

    public void setDetSmallTextScale(float detSmallTextScale) {
        this.detSmallTextScale = detSmallTextScale;
    }

    public int getDetTileLongSide() {
        return detTileLongSide;
    }

    public void setDetTileLongSide(int detTileLongSide) {
        this.detTileLongSide = detTileLongSide;
    }

    public float getDetTileOverlap() {
        return detTileOverlap;
    }

    public void setDetTileOverlap(float detTileOverlap) {
        this.detTileOverlap = detTileOverlap;
    }
}
