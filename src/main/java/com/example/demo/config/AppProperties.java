package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * OCR 相关配置，对应 application.properties 中前缀为 {@code image-translation} 的属性。
 *
 * <p>通过 {@link ConfigurationProperties} 注解，Spring Boot 会把配置文件中的键值
 * 按「松散绑定」规则映射到本类的同名字段上：</p>
 * <pre>
 * image-translation.tessdata-path=./tessdata  ->  tessdataPath
 * image-translation.ocr-psm=6                 ->  ocrPsm
 * </pre>
 *
 * <p>本类标注了 {@code @Component}，因此会被组件扫描注册为 Bean，
 * 由 {@code Tess4jOcrService} 通过构造器注入使用。</p>
 */
@Component
@ConfigurationProperties(prefix = "image-translation")
public class AppProperties {

    /**
     * Tesseract 训练数据目录的「父路径」。
     *
     * <p>服务启动时会在此路径下创建 {@code tessdata/} 子目录，并把内置的
     * {@code eng.traineddata} 解压进去。注意字段名是「父路径」而不是模型目录本身：
     * 实际模型文件位于 {@code <tessdataPath>/tessdata/eng.traineddata}。</p>
     *
     * <p>默认 {@code ./tessdata}，即项目根目录下的 tessdata 文件夹。</p>
     */
    private String tessdataPath = "./tessdata";

    /**
     * Tesseract 页面分割模式（Page Segmentation Mode，简称 PSM）。
     *
     * <p>默认值为 6，即 {@code PSM_SINGLE_BLOCK}——假设整张图是一块统一的文本区域。
     * 这个模式对截图、海报、标识牌这类排版规整的图片识别效果较好；
     * 若是密集小字或复杂版面，可尝试改为 3（PSM_AUTO）或 11（PSM_SPARSE_TEXT）。</p>
     */
    private int ocrPsm = 6;

    // ================= 内存优化（2026-11-26 P0 批次） =================

    /**
     * 输入图片长边上限（像素）。超过该值的图片在解码/归一化阶段等比缩小，
     * 让后续所有阶段的全图缓冲都有可预期的上界（P0-1）。
     */
    private int maxInputSide = 2560;

    /**
     * 输入图片像素总数上限。与长边上限共同决定归一化目标尺寸（P0-1）。
     */
    private long maxInputPixels = 8_000_000L;

    /**
     * 硬性像素上限：超过直接返回 413，不再解码（P0-1，防异常超大图撑爆内存）。
     */
    private long maxTotalPixels = 40_000_000L;

    /**
     * 同时进入翻译流水线的最大请求数（P0-4 并发闸门）。
     */
    private int translateMaxConcurrent = 2;

    /**
     * 闸门排队上限：并发满时最多再排队该数量的请求，超出直接 429（P0-4）。
     */
    private int translateMaxQueued = 4;

    /** P1-4：RENDER 阶段单图时间预算（毫秒），超过后只告警不中断。 */
    private int renderBudgetMs = 20000;

    /** P1-4：渲染阶段最大并发，与翻译并发解耦。 */
    private int renderMaxConcurrent = 2;

    /**
     * 是否保留 Tess4J 离线兜底引擎（P2-4）。
     * PP-OCR 可用时建议关闭：Tess4J 每次调用都要创建/持有 Tesseract 原生实例，
     * 长期运行原生内存只涨不落。设为 false 且前级引擎全部失败时返回 503。
     */
    private boolean tessEnabled = true;

    public String getTessdataPath() {
        return tessdataPath;
    }

    public void setTessdataPath(String tessdataPath) {
        this.tessdataPath = tessdataPath;
    }

    public int getOcrPsm() {
        return ocrPsm;
    }

    public void setOcrPsm(int ocrPsm) {
        this.ocrPsm = ocrPsm;
    }

    public int getMaxInputSide() {
        return maxInputSide;
    }

    public void setMaxInputSide(int maxInputSide) {
        this.maxInputSide = maxInputSide;
    }

    public long getMaxInputPixels() {
        return maxInputPixels;
    }

    public void setMaxInputPixels(long maxInputPixels) {
        this.maxInputPixels = maxInputPixels;
    }

    public long getMaxTotalPixels() {
        return maxTotalPixels;
    }

    public void setMaxTotalPixels(long maxTotalPixels) {
        this.maxTotalPixels = maxTotalPixels;
    }

    public int getTranslateMaxConcurrent() {
        return translateMaxConcurrent;
    }

    public void setTranslateMaxConcurrent(int translateMaxConcurrent) {
        this.translateMaxConcurrent = translateMaxConcurrent;
    }

    public int getTranslateMaxQueued() {
        return translateMaxQueued;
    }

    public void setTranslateMaxQueued(int translateMaxQueued) {
        this.translateMaxQueued = translateMaxQueued;
    }

    public int getRenderBudgetMs() {
        return renderBudgetMs;
    }

    public void setRenderBudgetMs(int renderBudgetMs) {
        this.renderBudgetMs = renderBudgetMs;
    }

    public int getRenderMaxConcurrent() {
        return renderMaxConcurrent;
    }

    public void setRenderMaxConcurrent(int renderMaxConcurrent) {
        this.renderMaxConcurrent = renderMaxConcurrent;
    }

    public boolean isTessEnabled() {
        return tessEnabled;
    }

    public void setTessEnabled(boolean tessEnabled) {
        this.tessEnabled = tessEnabled;
    }
}
