package com.example.demo.job;

import com.example.demo.config.JobProperties;
import com.example.demo.exception.ApiException;
import com.example.demo.export.ImageExportService;
import com.example.demo.model.TranslateResponse;
import com.example.demo.service.ImageTranslationPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;

import javax.imageio.ImageIO;

/**
 * 异步翻译任务服务（方案 3.6，P1-06：21~30 秒无进度）。
 *
 * <p>设计约束（方案 2.4）：</p>
 * <ul>
 *   <li>任务队列用 Spring 自带 {@link ThreadPoolExecutor}：固定 2 个 worker
 *       （与 LaMa 会话数一致），队列容量有限，满了返回 429；</li>
 *   <li>任务存储用带 TTL 的 {@link ConcurrentHashMap}：结果保留 30 分钟，
 *       过期查询返回 410；图片字节缓存在任务对象里，不落盘；</li>
 *   <li>取消：标记 {@code cancelRequested} 后由流水线在阶段边界中断。</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = "image-translation.jobs.enabled", havingValue = "true")
public class TranslationJobService {

    private static final Logger log = LoggerFactory.getLogger(TranslationJobService.class);

    private final ImageTranslationPipeline pipeline;
    private final ImageExportService exportService;
    private final JobProperties properties;
    /** 结果图仓库：按响应里的下载地址取回结果图字节（内存优化 P0-3）。 */
    private final com.example.demo.service.ResultImageStore resultImageStore;
    /** 有界队列线程池：队列满时 execute 抛 RejectedExecutionException → 429。 */
    private final ThreadPoolExecutor executor;
    /** 任务存储：jobId → 任务对象。 */
    private final Map<String, TranslationJob> jobs = new ConcurrentHashMap<>();
    /** SSE 订阅：jobId → 订阅者列表（方案 S11 进度事件推送）。 */
    private final Map<String, List<SseEmitter>> emitters = new ConcurrentHashMap<>();

    public TranslationJobService(ImageTranslationPipeline pipeline,
                                 ImageExportService exportService,
                                 JobProperties properties,
                                 com.example.demo.service.ResultImageStore resultImageStore) {
        this.pipeline = pipeline;
        this.exportService = exportService;
        this.properties = properties;
        this.resultImageStore = resultImageStore;
        ThreadFactory factory = new ThreadFactory() {
            private final AtomicInteger seq = new AtomicInteger();

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "job-worker-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        };
        this.executor = new ThreadPoolExecutor(
                properties.getWorkers(), properties.getWorkers(),
                0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(properties.getQueueSize()),
                factory);
    }

    /**
     * 提交异步翻译任务。
     *
     * @param file       上传的图片
     * @param sourceLang 源语言
     * @param targetLang 目标语言
     * @return 已入队的任务对象（状态 RUNNING）
     * @throws ApiException 文件为空 400；队列已满 429
     */
    public TranslationJob submit(MultipartFile file, String sourceLang, String targetLang) {
        if (file == null || file.isEmpty()) {
            throw new ApiException("请选择要翻译的图片");
        }
        purge();
        /*
         * 在请求线程内把上传内容复制进内存（≤10MB）：Tomcat 会在请求结束时清理
         * multipart 临时文件，异步 worker 里再读会 AccessDenied（阶段5 回归实测）。
         */
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new ApiException("读取图片失败: " + e.getMessage(), e);
        }
        TranslationJob job = new TranslationJob(UUID.randomUUID().toString(), file.getOriginalFilename());
        MultipartFile snapshot = new InMemoryMultipartFile(
                file.getName(), file.getOriginalFilename(), file.getContentType(), bytes);
        try {
            executor.execute(() -> run(job, snapshot, sourceLang, targetLang));
        } catch (RejectedExecutionException e) {
            // 任务类错误（方案 3.9）：繁忙返回 429，前端提示稍后重试
            throw new ApiException("当前翻译任务较多，请稍后再试", 429);
        }
        jobs.put(job.getId(), job);
        log.info("任务已提交：{}（{} -> {}），在队任务 {} 个", job.getId(), sourceLang, targetLang,
                executor.getTaskCount() - executor.getCompletedTaskCount());
        return job;
    }

    /** worker 执行体：跑流水线并落盘状态；取消与失败分别处理。 */
    private void run(TranslationJob job, MultipartFile file, String sourceLang, String targetLang) {
        try {
            TranslateResponse resp = pipeline.translate(file, sourceLang, targetLang,
                    (stage, percent) -> {
                        job.onProgress(stage, percent);
                        push(job, "progress", snapshot(job));
                    }, job::isCancelRequested);
            job.complete(resp);
            push(job, "done", snapshot(job));
            log.info("任务完成：{}，{} 行，复核告警 {} 项", job.getId(),
                    resp.lines().size(), resp.warnings().size());
        } catch (Exception e) {
            if (job.isCancelRequested()) {
                job.markCancelled();
                push(job, "cancelled", snapshot(job));
                log.info("任务已取消：{}", job.getId());
            } else {
                log.error("任务失败：{}", job.getId(), e);
                job.fail(e.getMessage() == null ? "服务异常，请稍后重试" : e.getMessage());
                push(job, "failed", snapshot(job));
            }
        }
        finishEmitters(job.getId());
    }

    /**
     * 订阅任务进度事件流（SSE）。建立连接后先推送一次当前快照，
     * 之后随阶段边界推送 progress，终态推送 done/failed/cancelled 并关闭。
     */
    public SseEmitter subscribe(String id) {
        TranslationJob job = get(id);
        SseEmitter emitter = new SseEmitter(0L);   // 不超时，由任务终态关闭
        List<SseEmitter> list = emitters.computeIfAbsent(id, k -> new CopyOnWriteArrayList<>());
        list.add(emitter);
        emitter.onCompletion(() -> list.remove(emitter));
        emitter.onTimeout(() -> list.remove(emitter));
        try {
            emitter.send(SseEmitter.event().name(
                    job.getStatus() == TranslationJob.Status.RUNNING ? "progress" : "done")
                    .data(snapshot(job)));
        } catch (IOException e) {
            list.remove(emitter);
        }
        return emitter;
    }

    /** 向该任务的所有订阅者推送事件；发送失败的订阅者直接剔除。 */
    private void push(TranslationJob job, String event, Map<String, Object> data) {
        List<SseEmitter> list = emitters.get(job.getId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(event).data(data));
            } catch (IOException | IllegalStateException e) {
                list.remove(emitter);
            }
        }
    }

    /** 任务进入终态后关闭全部订阅。 */
    private void finishEmitters(String id) {
        List<SseEmitter> list = emitters.remove(id);
        if (list != null) {
            for (SseEmitter emitter : list) {
                emitter.complete();
            }
        }
    }

    /** 任务状态的对外快照（JSON 结构见方案 S11：stage / progress / cancel）。 */
    public Map<String, Object> snapshot(TranslationJob job) {
        return Map.of(
                "jobId", job.getId(),
                "status", job.getStatus().name(),
                "stage", job.getStage(),
                "progress", job.getProgress(),
                "warnings", job.getWarnings(),
                "needsReview", job.isNeedsReview(),
                "error", job.getError() == null ? "" : job.getError());
    }

    /**
     * 查询任务状态。
     *
     * @param id 任务 id
     * @return 任务对象
     * @throws ApiException 已过期 410；不存在 404（方案 3.9 任务类错误）
     */
    public TranslationJob get(String id) {
        purge();
        TranslationJob job = jobs.get(id);
        if (job == null) {
            throw new ApiException("任务不存在或已被清理", 404);
        }
        if (job.getStatus() == TranslationJob.Status.EXPIRED) {
            throw new ApiException("任务结果已过期（仅保留有限时长）", 410);
        }
        return job;
    }

    /**
     * 获取任务结果（仅在 DONE 状态可用）。
     *
     * @throws ApiException 未完成 409
     */
    public TranslateResponse result(String id) {
        TranslationJob job = get(id);
        if (job.getStatus() != TranslationJob.Status.DONE) {
            throw new ApiException("任务尚未完成，当前状态：" + job.getStatus(), 409);
        }
        return job.getResponse();
    }

    /**
     * 按格式导出结果图（方案 3.7 / S12）。默认沿用原图格式。
     *
     * @param id     任务 id
     * @param format 导出格式（png/jpeg/bmp/webp/auto）
     * @return 文件字节、MIME 与下载文件名
     */
    public ExportedFile download(String id, String format) {
        TranslationJob job = get(id);
        if (job.getStatus() != TranslationJob.Status.DONE) {
            throw new ApiException("任务尚未完成，无法下载", 409);
        }
        try {
            // P0-3：响应体 image 是结果仓库下载地址，按 resultId 直接取回 PNG 字节
            String imageUrl = job.getResponse().image();
            String resultId = extractResultId(imageUrl);
            BufferedImage image = ImageIO.read(
                    new ByteArrayInputStream(resultImageStore.get(resultId)));
            if (image == null) {
                throw new ApiException("结果图片数据无法解码");
            }
            String resolved = exportService.resolveFormat(format, job.getOriginalFilename());
            ImageExportService.Exported exported = exportService.encode(image, resolved);
            String filename = exportService.buildFileName(
                    job.getOriginalFilename(), job.getResponse().targetLang(), exported.extension());
            return new ExportedFile(exported.bytes(), exported.mimeType(), filename);
        } catch (IOException e) {
            throw new ApiException("生成下载文件失败: " + e.getMessage(), e);
        }
    }

    /** 从下载地址 {@code /api/translate/{resultId}/image} 中解析 resultId。 */
    private String extractResultId(String imageUrl) {
        String prefix = "/api/translate/";
        String suffix = "/image";
        if (imageUrl == null || !imageUrl.startsWith(prefix) || !imageUrl.endsWith(suffix)) {
            throw new ApiException("结果图片不可用（地址格式异常）", 410);
        }
        return imageUrl.substring(prefix.length(), imageUrl.length() - suffix.length());
    }

    /** 下载文件的完整信息。 */
    public record ExportedFile(byte[] bytes, String mimeType, String filename) {
    }

    /**
     * 取消任务（DELETE /api/jobs/{id}）。
     *
     * @throws ApiException 任务已结束 409
     */
    public TranslationJob cancel(String id) {
        TranslationJob job = get(id);
        if (job.getStatus() != TranslationJob.Status.RUNNING) {
            throw new ApiException("任务已结束，无法取消", 409);
        }
        job.requestCancel();
        log.info("收到取消请求：{}", job.getId());
        return job;
    }

    /**
     * 清理过期任务：超过 TTL 的任务标记 EXPIRED（后续查询返回 410），
     * 过期且超过宽限期（至少 60 秒，且大于 2×TTL）的从内存移除，防止无限增长。
     */
    private void purge() {
        long ttl = TimeUnit.MINUTES.toMillis(properties.getTtlMinutes());
        long grace = Math.max(ttl * 2, TimeUnit.SECONDS.toMillis(60));
        for (TranslationJob job : jobs.values()) {
            if (job.getStatus() == TranslationJob.Status.RUNNING) {
                continue;
            }
            if (job.getStatus() != TranslationJob.Status.EXPIRED && job.isExpired(ttl)) {
                job.markExpired();
            } else if (job.getStatus() == TranslationJob.Status.EXPIRED
                    && job.isExpired(grace)) {
                jobs.remove(job.getId());
            }
        }
    }
}
