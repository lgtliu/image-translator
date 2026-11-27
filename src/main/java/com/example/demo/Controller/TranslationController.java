package com.example.demo.controller;

import com.example.demo.model.AppConfigResponse;
import com.example.demo.model.TranslateResponse;
import com.example.demo.service.ImageTranslationPipeline;
import com.example.demo.service.OcrService;
import com.example.demo.service.ResultImageStore;
import com.example.demo.service.SmartTranslationService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图片翻译网站的 REST 接口控制器。
 *
 * <p>{@code @RestController} = {@code @Controller} + {@code @ResponseBody}，
 * 表示本类的方法返回值会直接序列化成 JSON（而不是跳转到模板页面）。</p>
 *
 * <p>本类刻意保持「薄」：只负责接收 HTTP 参数、转交业务层、
 * 返回结果。所有业务逻辑都在 {@link ImageTranslationPipeline} 中，
 * 异常则由全局的 {@code GlobalExceptionHandler} 统一处理。</p>
 *
 * <p>对外提供三个接口：</p>
 * <ul>
 *   <li>{@code GET  /api/health}    —— 健康检查；</li>
 *   <li>{@code GET  /api/config}    —— 前端初始化配置；</li>
 *   <li>{@code POST /api/translate} —— 核心的图片翻译。</li>
 * </ul>
 */
@RestController
public class TranslationController {

    /**
     * 支持翻译到的目标语言列表。
     *
     * <p>这些是模型翻译的目标语言，不依赖 OCR 模型文件，因此可以固定写死。
     * 语言代码遵循 OpenAI/常见翻译 API 的习惯（zh-CN、ja、ko 等），
     * 同时会被 {@code LlmTranslationService.languageName()} 转成英文名称写进提示词。</p>
     */
    private static final List<AppConfigResponse.LanguageOption> TARGETS = List.of(
            new AppConfigResponse.LanguageOption("zh-CN", "简体中文"),
            new AppConfigResponse.LanguageOption("en", "English"),
            new AppConfigResponse.LanguageOption("ja", "日本語"),
            new AppConfigResponse.LanguageOption("ko", "한국어"),
            new AppConfigResponse.LanguageOption("fr", "Français"),
            new AppConfigResponse.LanguageOption("de", "Deutsch"),
            new AppConfigResponse.LanguageOption("es", "Español"),
            new AppConfigResponse.LanguageOption("ru", "Русский")
    );

    /** 翻译主流程门面。 */
    private final ImageTranslationPipeline pipeline;
    /** OCR 服务，用于查询当前可用的源语言。 */
    private final OcrService ocrService;
    /** 翻译服务，用于向前端暴露当前引擎配置。 */
    private final SmartTranslationService translationService;
    /** 任务配置，向前端暴露异步任务开关（jobs.enabled）。 */
    private final com.example.demo.config.JobProperties jobProperties;
    /** 结果图仓库：按 resultId 取回结果图字节（内存优化 P0-3）。 */
    private final ResultImageStore resultImageStore;

    /**
     * 构造器注入三个服务。
     *
     * @param pipeline           翻译流水线
     * @param ocrService         OCR 服务
     * @param translationService 翻译服务
     * @param jobProperties      异步任务配置
     * @param resultImageStore   结果图仓库
     */
    public TranslationController(ImageTranslationPipeline pipeline,
                                 OcrService ocrService,
                                 SmartTranslationService translationService,
                                 com.example.demo.config.JobProperties jobProperties,
                                 ResultImageStore resultImageStore) {
        this.pipeline = pipeline;
        this.ocrService = ocrService;
        this.translationService = translationService;
        this.jobProperties = jobProperties;
        this.resultImageStore = resultImageStore;
    }

    /**
     * 健康检查接口。
     *
     * <p>可用于探测服务是否存活，以及当前安装了哪些 OCR 语言模型。
     * 排查问题时访问 {@code /api/health}，若 {@code ocrLanguages} 只有 eng，
     * 就说明中文模型尚未放入 tessdata 目录。</p>
     *
     * @return 含 status、service 和 ocrLanguages 的 Map，会被序列化为 JSON
     */
    @GetMapping("/api/health")
    public Map<String, Object> health() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "UP");
        result.put("service", "image-translator");
        result.put("ocrLanguages", ocrService.availableLanguages());
        return result;
    }

    /**
     * 前端初始化配置接口。
     *
     * <p>页面加载时首先调用它，据返回的源语言列表动态生成下拉框，
     * 并根据 translationConfigured 决定引擎徽标的颜色。
     * 这样新增语言模型或切换翻译引擎时都不用改前端代码。</p>
     *
     * @return 前端渲染所需的全部配置
     */
    @GetMapping("/api/config")
    public AppConfigResponse config() {
        List<AppConfigResponse.LanguageOption> sources = new ArrayList<>();
        // 第一项固定为「自动检测」，作为默认选项；后端会按字符特征挑选最佳语言
        sources.add(new AppConfigResponse.LanguageOption("auto", "自动检测"));
        // 其余源语言由磁盘上实际存在的模型文件决定，而不是写死
        for (String code : ocrService.availableLanguages()) {
            sources.add(new AppConfigResponse.LanguageOption(code, labelFor(code)));
        }
        return new AppConfigResponse(sources, TARGETS,
                translationService.configuredEngineName(),
                translationService.isModelConfigured(),
                jobProperties.isEnabled());
    }

    /**
     * 核心接口：上传图片并返回翻译后的图片。
     *
     * <p>请求格式为 {@code multipart/form-data}，包含三个字段：</p>
     * <ul>
     *   <li>{@code image} —— 必填，图片文件；</li>
     *   <li>{@code sourceLang} —— 可选，默认 auto（自动检测图片文字语言）；</li>
     *   <li>{@code targetLang} —— 可选，默认 zh-CN。</li>
     * </ul>
     *
     * <p>方法体本身没有业务逻辑，直接委托给流水线；
     * 文件为空、格式错误、模型降级等情况都由下层处理并体现在响应中。</p>
     *
     * @param image      上传的图片
     * @param sourceLang 源语言代码
     * @param targetLang 目标语言代码
     * @return 含 Data URL 图片和翻译明细的响应
     */
    @PostMapping("/api/translate")
    public TranslateResponse translate(
            @RequestParam("image") MultipartFile image,
            @RequestParam(value = "sourceLang", defaultValue = "auto") String sourceLang,
            @RequestParam(value = "targetLang", defaultValue = "zh-CN") String targetLang) {
        return pipeline.translate(image, sourceLang, targetLang);
    }

    /**
     * 结果图下载接口（内存优化 P0-3）。
     *
     * <p>{@code POST /api/translate} 的响应体 {@code image} 字段现在是本地址
     * （{@code /api/translate/{resultId}/image}），前端 {@code <img src>} 与
     * {@code fetch().blob()} 可直接使用，替代旧的 Base64 Data URL——
     * 同一张结果图不再在响应 JSON 里复制出 PNG 字节、Base64 字符串两份副本。</p>
     *
     * @param resultId 流水线返回的结果 id
     * @return PNG 字节流；结果已过期返回 410
     */
    @GetMapping("/api/translate/{resultId}/image")
    public ResponseEntity<byte[]> resultImage(@PathVariable String resultId) {
        byte[] png = resultImageStore.get(resultId);
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .header(HttpHeaders.CACHE_CONTROL, "private, max-age=1800")
                .body(png);
    }

    /**
     * 把语言代码转换成界面展示用的中文标签。
     *
     * @param code 语言代码，如 eng / chi_sim / eng+chi_sim
     * @return 人类可读的标签；未收录的代码原样返回
     */
    private String labelFor(String code) {
        return switch (code) {
            case "eng" -> "English（英文）";
            case "chi_sim" -> "中文简体";
            case "eng+chi_sim", "chi_sim+eng" -> "中英混合";
            default -> code;
        };
    }
}
