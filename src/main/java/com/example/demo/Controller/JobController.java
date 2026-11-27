package com.example.demo.controller;

import com.example.demo.job.TranslationJob;
import com.example.demo.job.TranslationJobService;
import com.example.demo.model.TranslateResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;

/**
 * 异步任务接口（方案 3.6 / S11，P1-06：长耗时无进度）。
 *
 * <p>开关 {@code image-translation.jobs.enabled=true} 时才注册（@ConditionalOnProperty），
 * 关闭时前端继续使用同步 {@code POST /api/translate}，接口语义不变。</p>
 *
 * <p>端点：</p>
 * <ul>
 *   <li>{@code POST   /api/jobs}                —— 提交任务，返回 202 + jobId；</li>
 *   <li>{@code GET    /api/jobs/{id}}            —— 查询 stage / progress / warnings；</li>
 *   <li>{@code GET    /api/jobs/{id}/result}      —— 完成后取完整响应（同同步接口结构）；</li>
 *   <li>{@code GET    /api/jobs/{id}/download}    —— 按格式下载结果文件（S12）；</li>
 *   <li>{@code DELETE /api/jobs/{id}}            —— 取消任务；</li>
 *   <li>{@code GET    /api/jobs/{id}/events}      —— SSE 进度事件流。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/jobs")
@ConditionalOnProperty(name = "image-translation.jobs.enabled", havingValue = "true")
public class JobController {

    private final TranslationJobService jobService;

    public JobController(TranslationJobService jobService) {
        this.jobService = jobService;
    }

    /**
     * 提交异步翻译任务。
     *
     * <p>请求体与 {@code POST /api/translate} 相同（multipart：image + sourceLang + targetLang），
     * 返回 202 与 jobId，前端轮询 {@code GET /api/jobs/{id}} 或订阅 SSE。</p>
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> submit(
            @RequestParam("image") MultipartFile image,
            @RequestParam(value = "sourceLang", defaultValue = "auto") String sourceLang,
            @RequestParam(value = "targetLang", defaultValue = "zh-CN") String targetLang) {
        TranslationJob job = jobService.submit(image, sourceLang, targetLang);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of(
                "jobId", job.getId(),
                "status", job.getStatus().name(),
                "progressUrl", "/api/jobs/" + job.getId(),
                "eventsUrl", "/api/jobs/" + job.getId() + "/events"));
    }

    /** 查询任务状态：stage / progress / warnings / needsReview（方案 S11）。 */
    @GetMapping("/{id}")
    public Map<String, Object> status(@PathVariable String id) {
        return jobService.snapshot(jobService.get(id));
    }

    /** 任务完成后返回完整结果，结构与 {@code POST /api/translate} 的响应一致。 */
    @GetMapping("/{id}/result")
    public TranslateResponse result(@PathVariable String id) {
        return jobService.result(id);
    }

    /**
     * 下载结果图（方案 3.7 / S12）。默认沿用原图格式，可用 {@code format} 参数指定；
     * 文件名为「原图名-目标语言.扩展名」，通过 Content-Disposition 透传。
     */
    @GetMapping("/{id}/download")
    public ResponseEntity<byte[]> download(@PathVariable String id,
                                           @RequestParam(value = "format", defaultValue = "auto") String format) {
        TranslationJobService.ExportedFile file = jobService.download(id, format);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + urlEncode(file.filename()))
                .contentType(MediaType.parseMediaType(file.mimeType()))
                .body(file.bytes());
    }

    /** 取消任务：标记后流水线在下一个阶段边界中断，状态变为 CANCELLED。 */
    @DeleteMapping("/{id}")
    public Map<String, Object> cancel(@PathVariable String id) {
        return jobService.snapshot(jobService.cancel(id));
    }

    /** SSE 进度事件流：progress / done / failed / cancelled。 */
    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(@PathVariable String id) {
        return jobService.subscribe(id);
    }

    /** RFC 5987 编码，保证中文文件名在各浏览器下不乱码。 */
    private String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }
}
