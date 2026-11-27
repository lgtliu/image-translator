package com.example.demo.job;

import com.example.demo.config.ExportProperties;
import com.example.demo.config.JobProperties;
import com.example.demo.exception.ApiException;
import com.example.demo.export.ImageExportService;
import com.example.demo.model.TranslateResponse;
import com.example.demo.service.ImageTranslationPipeline;
import com.example.demo.service.ResultImageStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 异步任务服务单测（方案阶段4，P1-06）。
 *
 * <p>用桩流水线（不加载模型、不联网）覆盖四条关键路径：</p>
 * <ol>
 *   <li>提交 → 完成：进度到 100、状态 DONE、结果可下载（S12 文件名）；</li>
 *   <li>取消：流水线收到取消探针后中断，状态 CANCELLED；</li>
 *   <li>队列已满：提交返回 429（方案 3.9 任务类错误）；</li>
 *   <li>TTL 过期：查询返回 410。</li>
 * </ol>
 */
class TranslationJobServiceTest {

    /** 结果图仓库（内存优化 P0-3 后响应体 image 是仓库下载地址）。 */
    private static final ResultImageStore STORE = new ResultImageStore();

    /** 构造一个最小可用的完整响应（图片存入结果仓库，7 参兼容构造器）。 */
    private static TranslateResponse stubResponse() throws Exception {
        BufferedImage image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, 0xFFFFFF);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return new TranslateResponse(STORE.url(STORE.put(out.toByteArray())), List.of(), "stub",
                "eng", "zh-CN", "翻译完成", "English（英文）");
    }

    /**
     * 可编程的桩流水线：不执行真实翻译，按脚本响应进度/取消/阻塞。
     */
    private static ImageTranslationPipeline stubPipeline(ProgressScript script) {
        // 业务依赖传 null：桩不触碰任何真实服务；闸门与结果仓库用真实空实现
        return new ImageTranslationPipeline(null, null, null, null, null, null,
                new ResultImageStore(), new com.example.demo.config.AppProperties(),
                new com.example.demo.edit.EditSessionStore()) {
            @Override
            public TranslateResponse translate(org.springframework.web.multipart.MultipartFile file,
                                               String sourceLang, String targetLang,
                                               ProgressListener progress,
                                               BooleanSupplier cancelled) {
                try {
                    return script.run(progress, cancelled);
                } catch (Exception e) {
                    if (e instanceof RuntimeException rt) {
                        throw rt;
                    }
                    throw new RuntimeException(e);
                }
            }
        };
    }

    /** 桩脚本的函数式描述：progress 上报进度，cancelled 查询取消标记。 */
    private interface ProgressScript {
        TranslateResponse run(ImageTranslationPipeline.ProgressListener progress,
                              BooleanSupplier cancelled) throws Exception;
    }

    @Test
    @DisplayName("提交任务 → 完成：进度 100、状态 DONE、下载文件名含原图名与目标语言")
    void submitAndComplete() throws Exception {
        ImageTranslationPipeline pipeline = stubPipeline((progress, cancelled) -> {
            progress.onProgress("LAYOUT", 30);
            progress.onProgress("TRANSLATE", 60);
            return stubResponse();
        });
        TranslationJobService service = new TranslationJobService(
                pipeline, new ImageExportService(new ExportProperties()), new JobProperties(), STORE);

        TranslationJob job = service.submit(multipart("photo.png"), "auto", "zh-CN");
        waitUntil(() -> job.getStatus() == TranslationJob.Status.DONE, 5);

        assertEquals(TranslationJob.Status.DONE, job.getStatus());
        assertEquals(100, job.getProgress());
        assertNotNull(service.result(job.getId()));
        assertEquals(0, job.getWarnings().size());

        // 下载（S12）：photo.png + zh-CN + PNG → photo-zh-CN.png
        TranslationJobService.ExportedFile file = service.download(job.getId(), "auto");
        assertTrue(file.bytes().length > 0);
        assertEquals("image/png", file.mimeType());
        assertEquals("photo-zh-CN.png", file.filename());
    }

    @Test
    @DisplayName("取消任务：流水线在阶段边界感知取消并中断，状态 CANCELLED")
    void cancelRunningJob() throws Exception {
        AtomicInteger cancelChecks = new AtomicInteger();
        ImageTranslationPipeline pipeline = stubPipeline((progress, cancelled) -> {
            progress.onProgress("LAYOUT", 20);
            // 模拟 OCR 等长耗时：直到被取消或超时才返回
            long deadline = System.currentTimeMillis() + 10_000;
            while (!cancelled.getAsBoolean()) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("取消探针未被轮询到");
                }
                Thread.sleep(20);
            }
            cancelChecks.incrementAndGet();
            throw new ApiException("任务已取消", 409);
        });
        TranslationJobService service = new TranslationJobService(
                pipeline, new ImageExportService(new ExportProperties()), new JobProperties(), STORE);

        TranslationJob job = service.submit(multipart("photo.png"), "auto", "zh-CN");
        waitUntil(() -> job.getProgress() >= 20, 5);
        service.cancel(job.getId());
        waitUntil(() -> job.getStatus() == TranslationJob.Status.CANCELLED, 5);

        assertEquals(TranslationJob.Status.CANCELLED, job.getStatus());
        assertEquals(1, cancelChecks.get());
        // 已取消的任务不允许再取消或取结果
        ApiException conflict = assertThrows(ApiException.class, () -> service.cancel(job.getId()));
        assertEquals(409, conflict.getStatus());
    }

    @Test
    @DisplayName("队列已满：第 3 个任务被拒绝并返回 429")
    void submitRejectedWhenQueueFull() throws Exception {
        CountDownLatch blocker = new CountDownLatch(1);
        // 桩：只有测试放行（latch 归零）才结束，用来占住唯一的 worker
        ImageTranslationPipeline pipeline = stubPipeline((progress, cancelled) -> {
            blocker.await(15, TimeUnit.SECONDS);
            return stubResponse();
        });
        JobProperties props = new JobProperties();
        props.setWorkers(1);
        props.setQueueSize(1);
        TranslationJobService service = new TranslationJobService(
                pipeline, new ImageExportService(new ExportProperties()), props, STORE);

        TranslationJob first = service.submit(multipart("a.png"), "auto", "zh-CN");
        TranslationJob queued = service.submit(multipart("b.png"), "auto", "zh-CN");
        // worker 被占用、队列容量 1 已用满 → 第三个任务应被拒绝
        ApiException tooMany = assertThrows(ApiException.class,
                () -> service.submit(multipart("c.png"), "auto", "zh-CN"));
        assertEquals(429, tooMany.getStatus(), "队列满时应返回 429");

        // 放行并等待任务结束，避免泄漏线程上下文
        blocker.countDown();
        waitUntil(() -> first.getStatus() == TranslationJob.Status.DONE, 10);
        waitUntil(() -> queued.getStatus() == TranslationJob.Status.DONE, 10);
    }

    @Test
    @DisplayName("TTL 过期：完成后超时的任务查询返回 410")
    void expiredJobReturns410() throws Exception {
        ImageTranslationPipeline pipeline = stubPipeline((progress, cancelled) -> stubResponse());
        JobProperties props = new JobProperties();
        props.setTtlMinutes(0);   // 保留 0 分钟：完成即过期
        TranslationJobService service = new TranslationJobService(
                pipeline, new ImageExportService(new ExportProperties()), props, STORE);

        TranslationJob job = service.submit(multipart("photo.png"), "auto", "zh-CN");
        waitUntil(() -> job.getStatus() == TranslationJob.Status.DONE, 5);

        ApiException gone = assertThrows(ApiException.class, () -> service.get(job.getId()));
        assertEquals(410, gone.getStatus());
        ApiException resultGone = assertThrows(ApiException.class, () -> service.result(job.getId()));
        assertEquals(410, resultGone.getStatus());
    }

    @Test
    @DisplayName("文件为空：提交直接返回 400（文件类错误）")
    void emptyFileRejected() {
        ImageTranslationPipeline pipeline = stubPipeline((progress, cancelled) -> stubResponse());
        TranslationJobService service = new TranslationJobService(
                pipeline, new ImageExportService(new ExportProperties()), new JobProperties(), STORE);
        MockMultipartFile empty = new MockMultipartFile(
                "image", "empty.png", "image/png", new byte[0]);
        ApiException bad = assertThrows(ApiException.class,
                () -> service.submit(empty, "auto", "zh-CN"));
        assertEquals(400, bad.getStatus());
    }

    // ==================== 辅助方法 ====================

    private static MockMultipartFile multipart(String name) throws Exception {
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return new MockMultipartFile("image", name, "image/png", out.toByteArray());
    }

    /** 轮询等待条件成立；超时视为断言失败。 */
    private static void waitUntil(java.util.function.BooleanSupplier condition,
                                  int timeoutSeconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutSeconds * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        org.junit.jupiter.api.Assertions.fail("等待条件超时（" + timeoutSeconds + "s）");
    }
}
