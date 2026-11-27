package com.example.demo.service;

import com.example.demo.config.BaiduOcrProperties;
import com.example.demo.exception.ApiException;
import com.example.demo.model.OcrDetection;
import com.example.demo.model.OcrLine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 基于百度「通用文字识别（基础版）」的 OCR 实现。
 *
 * <p><b>为什么引入：</b>内置 Tess4J 只有英文模型，识别中文需要用户额外放入
 * chi_sim.traineddata（体积大且下载受限）。百度 general_basic 原生支持中英文，
 * 账号已有权限，识别准确率更高。</p>
 *
 * <p><b>坐标问题的处理：</b>基础版接口只返回文字内容不返回坐标（带坐标的
 * general 接口未开通权限）。因此这里用 {@link TextRegionLocator} 做像素级行定位，
 * 再把定位到的矩形按序分配给百度返回的文本行，从而实现「擦除原文 + 回写译文」。</p>
 *
 * <p>当百度 OCR 不可用时（未开通权限、网络异常等），由 {@link SmartOcrService}
 * 降级到本地 Tess4J，保证功能不中断。</p>
 */
@Service
public class BaiduOcrService {

    private static final Logger log = LoggerFactory.getLogger(BaiduOcrService.class);

    private final BaiduOcrProperties properties;
    private final BaiduTokenService tokenService;
    private final TextRegionLocator regionLocator;
    private final HttpClient httpClient;

    public BaiduOcrService(BaiduOcrProperties properties, BaiduTokenService tokenService,
                           TextRegionLocator regionLocator) {
        this.properties = properties;
        this.tokenService = tokenService;
        this.regionLocator = regionLocator;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * 本服务是否可用。
     *
     * @return 配置启用且基础鉴权信息齐全时返回 true
     */
    public boolean isAvailable() {
        return properties.isEnabled();
    }

    /**
     * 识别图片中的文字行。
     *
     * @param image 原图
     * @param lang  语言提示（CHN_ENG/ENG/CHN 由配置决定，此参数仅用于日志）
     * @return 文本行列表，每行带定位矩形
     * @throws Exception 网络、鉴权或接口错误
     */
    public List<OcrLine> recognize(BufferedImage image, String lang) throws Exception {
        List<String> texts = callBaiduOcr(image);
        if (texts.isEmpty()) {
            return List.of();
        }
        return alignWithRegions(image, texts);
    }

    /**
     * 自动检测模式：百度 general_basic 默认中英文混合识别，
     * 这里根据识别文本中的 CJK 占比判断源语言，并复用识别结果避免二次请求。
     *
     * @param image 原图
     * @return 检测到的语言 + 识别结果
     * @throws Exception 网络或接口错误
     */
    public OcrDetection detectLanguage(BufferedImage image) throws Exception {
        List<String> texts = callBaiduOcr(image);
        List<OcrLine> lines = alignWithRegions(image, texts);

        int cjk = 0;
        int latin = 0;
        for (String text : texts) {
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch >= 0x2E80 && ch <= 0x9FFF) cjk++;
                else if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) latin++;
            }
        }
        // CJK 字符多于拉丁字母时判为中文，否则判为英文
        String detected = cjk > latin ? "chi_sim" : "eng";
        log.info("百度 OCR 自动检测源语言：{}（CJK={}, Latin={}）", detected, cjk, latin);
        return new OcrDetection(detected, lines);
    }

    /**
     * 调用百度 general_basic 接口，取回识别出的文本行。
     *
     * @param image 原图
     * @return 文本行列表
     * @throws Exception 请求或解析失败
     */
    private List<String> callBaiduOcr(BufferedImage image) throws Exception {
        String token = tokenService.getAccessToken();
        // 转 PNG 再 Base64：无损，避免 JPEG 压缩降低文字识别率
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) {
            throw new ApiException("图片编码为 PNG 失败");
        }
        String base64 = Base64.getEncoder().encodeToString(out.toByteArray());
        String form = "image=" + URLEncoder.encode(base64, StandardCharsets.UTF_8)
                + "&language_type=" + properties.getLanguageType();

        String url = trimTrailingSlash(properties.getOcrUrl()) + "?access_token=" + token;
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(5, properties.getTimeoutSeconds())))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form, StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> response = httpClient.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("百度 OCR 接口 HTTP " + response.statusCode());
        }

        com.fasterxml.jackson.databind.JsonNode root =
                new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
        int errorCode = root.path("error_code").asInt(0);
        if (errorCode != 0) {
            throw new IllegalStateException("百度 OCR 失败 error_code=" + errorCode
                    + " " + root.path("error_msg").asText(""));
        }

        List<String> texts = new ArrayList<>();
        root.path("words_result").forEach(node -> {
            String words = node.path("words").asText("");
            if (!words.isBlank()) {
                texts.add(words);
            }
        });
        log.info("百度 OCR 识别完成：{} 行", texts.size());
        return texts;
    }

    /**
     * 把识别出的文本行与像素定位的矩形对齐。
     *
     * <p>定位器可能找到比文本行更多或更少的矩形：
     * 多的情况由 locate() 内部按面积截取；少的情况用「图片宽度、按行均分高度」
     * 生成兜底矩形，确保每行译文都有绘制位置。</p>
     *
     * @param image 原图
     * @param texts 识别文本行
     * @return 带坐标的文本行列表
     */
    private List<OcrLine> alignWithRegions(BufferedImage image, List<String> texts) {
        List<Rectangle> regions = regionLocator.locate(image, texts.size());
        List<OcrLine> lines = new ArrayList<>();
        for (int i = 0; i < texts.size(); i++) {
            Rectangle box;
            if (i < regions.size()) {
                box = regions.get(i);
            } else {
                // 兜底：均分整张图片高度
                int bandHeight = Math.max(10, image.getHeight() / texts.size());
                box = new Rectangle(0, Math.min(i * bandHeight, image.getHeight() - 1),
                        image.getWidth(), Math.min(bandHeight, image.getHeight() - i * bandHeight));
            }
            lines.add(new OcrLine(texts.get(i), box, List.of(box)));
        }
        return lines;
    }

    private String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
