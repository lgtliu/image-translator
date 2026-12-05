package com.example.demo.service;

import com.example.demo.config.AppProperties;
import com.example.demo.exception.ApiException;
import com.example.demo.model.OcrDetection;
import com.example.demo.model.OcrLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * OCR 智能路由器：按优先级尝试多个引擎，保证任一可用引擎都能完成识别。
 *
 * <p><b>当前优先级：</b></p>
 * <ol>
 *   <li>{@link PpOcrService} —— 本地 PP-OCRv6（ONNX），精度高、自带坐标、数据不出网，首选；</li>
 *   <li>{@link BaiduOcrService} —— 百度通用 OCR，在线兜底（基础版无坐标，靠像素定位）；</li>
 *   <li>{@link Tess4jOcrService} —— 本地 Tess4J，完全离线的最终兜底
 *       （内存优化 P2-4：可用 {@code image-translation.tess.enabled=false} 关闭，
 *       PP-OCR 可用时建议关闭以避免 Tess4J 原生内存长期只涨不落）。</li>
 * </ol>
 *
 * <p>标注 {@code @Primary} 让注入 {@link OcrService} 的地方默认拿到这个路由实现，
 * 避免多个实现导致的注入歧义。</p>
 */
@Service
@Primary
public class SmartOcrService implements OcrService {

    private static final Logger log = LoggerFactory.getLogger(SmartOcrService.class);

    private final PpOcrService ppOcr;
    private final BaiduOcrService baiduOcr;
    private final Tess4jOcrService tess4jOcr;
    /** 应用配置：Tess4J 兜底开关（P2-4）。 */
    private final AppProperties properties;

    public SmartOcrService(PpOcrService ppOcr, BaiduOcrService baiduOcr, Tess4jOcrService tess4jOcr,
                           AppProperties properties) {
        this.ppOcr = ppOcr;
        this.baiduOcr = baiduOcr;
        this.tess4jOcr = tess4jOcr;
        this.properties = properties;
    }

    /**
     * 识别文字：按优先级尝试，每个引擎失败只记日志并继续下一个。
     *
     * @param image 原图
     * @param lang  语言代码
     * @return 文本行列表
     */
    @Override
    public List<OcrLine> recognize(BufferedImage image, String lang) {
        return recognize(image, lang, null);
    }

    @Override
    public List<OcrLine> recognize(BufferedImage image, String lang, int[] photoSkippedOut) {
        if (photoSkippedOut != null && photoSkippedOut.length > 0) {
            photoSkippedOut[0] = 0;
        }
        if (ppOcr.isAvailable()) {
            try {
                return ppOcr.recognize(image, lang, photoSkippedOut);
            } catch (Exception e) {
                log.warn("本地 PP-OCR 识别失败，尝试下一引擎：{}", e.getMessage());
            }
        }
        if (baiduOcr.isAvailable()) {
            try {
                return baiduOcr.recognize(image, lang);
            } catch (Exception e) {
                log.warn("百度 OCR 不可用，降级到 Tess4J：{}", e.getMessage());
            }
        }
        if (!properties.isTessEnabled()) {
            throw new ApiException("所有 OCR 引擎均不可用（本地 PP-OCR 与百度 OCR 失败，Tess4J 已关闭）", 503);
        }
        return tess4jOcr.recognize(image, lang);
    }

    /**
     * 自动检测语言并识别：按优先级尝试。
     *
     * @param image 原图
     * @return 检测结果
     */
    @Override
    public OcrDetection detectLanguage(BufferedImage image) {
        return detectLanguage(image, null);
    }

    @Override
    public OcrDetection detectLanguage(BufferedImage image, int[] photoSkippedOut) {
        if (photoSkippedOut != null && photoSkippedOut.length > 0) {
            photoSkippedOut[0] = 0;
        }
        if (ppOcr.isAvailable()) {
            try {
                return ppOcr.detectLanguage(image, photoSkippedOut);
            } catch (Exception e) {
                log.warn("本地 PP-OCR 检测失败，尝试下一引擎：{}", e.getMessage());
            }
        }
        if (baiduOcr.isAvailable()) {
            try {
                return baiduOcr.detectLanguage(image);
            } catch (Exception e) {
                log.warn("百度 OCR 检测不可用，降级到 Tess4J：{}", e.getMessage());
            }
        }
        if (!properties.isTessEnabled()) {
            throw new ApiException("所有 OCR 引擎均不可用（本地 PP-OCR 与百度 OCR 失败，Tess4J 已关闭）", 503);
        }
        return tess4jOcr.detectLanguage(image);
    }

    /**
     * 可用的源语言列表。
     *
     * <p>PP-OCR 与百度 OCR 都原生支持中文，因此启用任一引擎即可提供
     * chi_sim 与中英混合选项，无需本地 tessdata 模型文件。</p>
     *
     * @return 语言代码列表
     */
    @Override
    public List<String> availableLanguages() {
        List<String> langs = new ArrayList<>(tess4jOcr.availableLanguages());
        if (ppOcr.isAvailable() || baiduOcr.isAvailable()) {
            if (!langs.contains("chi_sim")) langs.add("chi_sim");
            if (langs.contains("eng") && !langs.contains("eng+chi_sim")) {
                langs.add("eng+chi_sim");
            }
        }
        return langs;
    }
}
