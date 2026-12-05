package com.example.demo.controller;

import com.example.demo.apikey.ApiKeyAuthInterceptor;
import com.example.demo.apikey.ApiKeyRecord;
import com.example.demo.apikey.ByteArrayMultipartFile;
import com.example.demo.apikey.UsageService;
import com.example.demo.config.ApiKeyProperties;
import com.example.demo.exception.ApiException;
import com.example.demo.model.TranslateResponse;
import com.example.demo.service.ImageTranslationPipeline;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 第三方开放接口（{@code /api/open/v1/**}）：凭 API Key 调用的图片翻译。
 *
 * <p>与站内 {@code /api/translate} 复用同一条翻译流水线，区别在于：</p>
 * <ul>
 *   <li>必须携带有效 API Key（由 {@link ApiKeyAuthInterceptor} 统一鉴权）；</li>
 *   <li>额外支持 {@code imageUrl} 方式传图（服务端代下载）；</li>
 *   <li>响应头附带当日配额余量（X-Quota-*），便于调用方自查；</li>
 *   <li>每次调用（含失败）写入审计日志。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/open/v1")
public class OpenApiController {

    private static final Logger log = LoggerFactory.getLogger(OpenApiController.class);

    /** 允许代下载的图片 MIME 前缀。 */
    private static final String IMAGE_CONTENT_TYPE_PREFIX = "image/";

    private final ImageTranslationPipeline pipeline;
    private final UsageService usageService;
    private final ApiKeyProperties properties;
    private final HttpClient httpClient;

    public OpenApiController(ImageTranslationPipeline pipeline,
                             UsageService usageService,
                             ApiKeyProperties properties) {
        this.pipeline = pipeline;
        this.usageService = usageService;
        this.properties = properties;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getUrlDownloadTimeoutMs()))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    /**
     * 核心开放接口：图片翻译。
     *
     * <p>两种传图方式二选一：</p>
     * <ol>
     *   <li>{@code multipart/form-data} 的 {@code image} 文件字段；</li>
     *   <li>普通表单/查询参数 {@code imageUrl}（公网可访问的图片地址，
     *       服务端限时 15 秒、限 10MB 代下载）。</li>
     * </ol>
     *
     * <p>成功时返回与站内一致的 {@link TranslateResponse}，并在响应头附加
     * {@code X-Quota-Limit} / {@code X-Quota-Remaining} / {@code X-Quota-Used}。</p>
     */
    @PostMapping(value = "/translate", consumes = MediaType.ALL_VALUE)
    public TranslateResponse translate(
            @RequestParam(value = "image", required = false) MultipartFile image,
            @RequestParam(value = "imageUrl", required = false) String imageUrl,
            @RequestParam(value = "sourceLang", defaultValue = "auto") String sourceLang,
            @RequestParam(value = "targetLang", defaultValue = "zh-CN") String targetLang,
            HttpServletRequest request,
            jakarta.servlet.http.HttpServletResponse response) {
        long start = System.currentTimeMillis();
        ApiKeyRecord key = currentKey(request);
        String ip = clientIp(request);

        MultipartFile source = resolveSource(image, imageUrl);
        try {
            TranslateResponse resp = pipeline.translate(source, sourceLang, targetLang);
            long remaining = usageService.recordSuccess(key, ip);
            quotaHeaders(response, key, remaining);
            usageService.logCall(key, "POST", "/api/open/v1/translate", 200,
                    System.currentTimeMillis() - start, ip, null);
            return resp;
        } catch (Exception e) {
            int status = (e instanceof ApiException api) ? api.getStatus() : 500;
            String error = e.getMessage();
            usageService.logCall(key, "POST", "/api/open/v1/translate", status,
                    System.currentTimeMillis() - start, ip,
                    error == null ? e.getClass().getSimpleName()
                            : error.substring(0, Math.min(error.length(), 200)));
            throw e;
        }
    }

    /**
     * 配额自查接口：返回当前 Key 的当日用量与余量。
     *
     * <p>响应结构：{@code {"keyId", "appName", "dailyQuota", "used",
     * "remaining", "date"}}；不限量时 {@code dailyQuota=-1、remaining=-1}。</p>
     */
    @GetMapping("/quota")
    public Map<String, Object> quota(HttpServletRequest request) {
        ApiKeyRecord key = currentKey(request);
        long used = usageService.usedToday(key);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyId", key.getId());
        body.put("appName", key.getAppName());
        body.put("callerId", key.getCallerId());
        body.put("dailyQuota", key.getDailyQuota());
        body.put("used", used);
        body.put("remaining", key.getDailyQuota() < 0 ? -1 : Math.max(key.getDailyQuota() - used, 0));
        body.put("date", java.time.LocalDate.now().toString());
        return body;
    }

    /* ---------------- 内部辅助 ---------------- */

    /**
     * 统一入参：image 文件与 imageUrl 必须且只能二选一。
     *
     * @throws ApiException 两者皆空 / 同时提供 / 下载失败时 400~502
     */
    private MultipartFile resolveSource(MultipartFile image, String imageUrl) {
        boolean hasFile = image != null && !image.isEmpty();
        boolean hasUrl = imageUrl != null && !imageUrl.isBlank();
        if (hasFile && hasUrl) {
            throw new ApiException("image 与 imageUrl 只能二选一");
        }
        if (hasFile) {
            return image;
        }
        if (!hasUrl) {
            throw new ApiException("缺少图片入参：请通过 multipart 的 image 字段上传，"
                    + "或提供 imageUrl 参数");
        }
        return download(imageUrl.trim());
    }

    /**
     * 服务端代下载图片并包装成 MultipartFile。
     *
     * <p>安全约束：仅接受 http/https、Content-Type 必须为 image/*、
     * 响应体不得超过 {@code apikey.max-url-image-bytes}，超限中断。</p>
     */
    private MultipartFile download(String imageUrl) {
        URI uri;
        try {
            uri = URI.create(imageUrl);
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                throw new IllegalArgumentException("仅支持 http/https");
            }
        } catch (Exception e) {
            throw new ApiException("imageUrl 非法：" + e.getMessage());
        }

        HttpRequest httpRequest;
        try {
            httpRequest = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofMillis(properties.getUrlDownloadTimeoutMs()))
                    .header("User-Agent", "image-translator-openapi/1.0")
                    .GET()
                    .build();
        } catch (IllegalArgumentException e) {
            throw new ApiException("imageUrl 非法：" + e.getMessage());
        }

        HttpResponse<byte[]> httpResponse;
        try {
            httpResponse = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException("图片下载被中断", e, 502);
        } catch (Exception e) {
            throw new ApiException("图片下载失败：" + e.getMessage(), e, 502);
        }

        if (httpResponse.statusCode() != 200) {
            throw new ApiException("imageUrl 返回状态码 " + httpResponse.statusCode() + "，无法下载图片", 502);
        }
        String contentType = httpResponse.headers().firstValue("Content-Type")
                .map(v -> v.split(";")[0].trim().toLowerCase(Locale.ROOT))
                .orElse("");
        if (!contentType.startsWith(IMAGE_CONTENT_TYPE_PREFIX)) {
            throw new ApiException("imageUrl 指向的不是图片（Content-Type=" + contentType + "）");
        }
        byte[] body = httpResponse.body();
        if (body == null || body.length == 0) {
            throw new ApiException("imageUrl 下载内容为空");
        }
        if (body.length > properties.getMaxUrlImageBytes()) {
            throw new ApiException("远程图片超过 "
                    + properties.getMaxUrlImageBytes() / 1024 / 1024 + "MB 上限", 413);
        }
        String filename = uri.getPath() == null || uri.getPath().isBlank()
                ? "remote-image" : uri.getPath();
        filename = filename.substring(filename.lastIndexOf('/') + 1);
        if (filename.isBlank() || !filename.contains(".")) {
            filename = "remote-" + contentType.substring(IMAGE_CONTENT_TYPE_PREFIX.length());
        }
        log.debug("[API-Key] imageUrl 代下载完成 {} bytes {}", body.length, contentType);
        return new ByteArrayMultipartFile("image", filename, contentType, body);
    }

    private ApiKeyRecord currentKey(HttpServletRequest request) {
        Object attr = request.getAttribute(ApiKeyAuthInterceptor.ATTR_KEY);
        if (!(attr instanceof ApiKeyRecord record)) {
            throw new ApiException("未完成鉴权（缺少有效的 API Key）", 401);
        }
        return record;
    }

    /** 把配额余量写入响应头，供调用方在代码里直接读取。 */
    private void quotaHeaders(jakarta.servlet.http.HttpServletResponse response,
                              ApiKeyRecord key, long remaining) {
        response.setHeader("X-Quota-Limit", String.valueOf(key.getDailyQuota()));
        response.setHeader("X-Quota-Remaining", String.valueOf(remaining));
    }

    /** 取真实来源 IP：优先反向代理头 X-Forwarded-For 的第一个值。 */
    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
