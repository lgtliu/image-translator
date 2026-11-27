package com.example.demo.job;

import com.example.demo.model.TranslateResponse;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一个异步翻译任务的运行时状态（方案 3.6 / S11）。
 *
 * <p>任务对象同时充当「进度看板」和「结果缓存」：
 * 图片字节缓存在任务对象里，不落盘；结果保留 TTL（默认 30 分钟）后过期。</p>
 */
public class TranslationJob {

    /** 任务状态机：运行中 → 完成 / 失败 / 已取消；完成后超过 TTL 进入已过期。 */
    public enum Status { RUNNING, DONE, FAILED, CANCELLED, EXPIRED }

    private final String id;
    /** 原图文件名，下载时用于生成「原图名-目标语言.ext」。 */
    private final String originalFilename;
    private final long createdAt = System.currentTimeMillis();

    private volatile Status status = Status.RUNNING;
    /** 当前阶段名：DECODE / LAYOUT / TRANSLATE / INPAINT / RENDER / ENCODE。 */
    private volatile String stage = "QUEUED";
    /** 总进度百分比 0~100。 */
    private volatile int progress;
    /** 可复核告警（擦除复核、译文回检等）。 */
    private final List<String> warnings = new CopyOnWriteArrayList<>();
    private volatile boolean needsReview;
    /** 任务失败时面向用户的原因（中文）。 */
    private volatile String error;
    private volatile long completedAt;

    /** 完成后的完整响应（含 Data URL 图片与逐行明细）。 */
    private volatile TranslateResponse response;
    /** 取消标记：流水线在阶段边界检查到后中断。 */
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    public TranslationJob(String id, String originalFilename) {
        this.id = id;
        this.originalFilename = originalFilename;
    }

    /** 进度回调入口（桥接 pipeline 的 ProgressListener）。 */
    public void onProgress(String stageName, int percent) {
        this.stage = stageName;
        this.progress = percent;
    }

    /** 任务完成：记录响应与告警，进入 DONE。 */
    public void complete(TranslateResponse resp) {
        this.response = resp;
        this.warnings.addAll(resp.warnings());
        this.needsReview = resp.needsReview();
        this.stage = "DONE";
        this.progress = 100;
        this.completedAt = System.currentTimeMillis();
        this.status = Status.DONE;
    }

    /** 任务失败：记录原因，进入 FAILED。 */
    public void fail(String message) {
        this.error = message;
        this.stage = "FAILED";
        this.completedAt = System.currentTimeMillis();
        this.status = Status.FAILED;
    }

    /** 用户请求取消：标记后由流水线在下一个阶段边界中断。 */
    public boolean requestCancel() {
        return cancelRequested.compareAndSet(false, true);
    }

    /** 标记为已取消（流水线已确认中断）。 */
    public void markCancelled() {
        this.stage = "CANCELLED";
        this.completedAt = System.currentTimeMillis();
        this.status = Status.CANCELLED;
    }

    /** 标记为已过期（超过 TTL，查询返回 410）。 */
    public void markExpired() {
        this.status = Status.EXPIRED;
    }

    /** @return 任务是否已超过保留时长 */
    public boolean isExpired(long ttlMillis) {
        long anchor = completedAt > 0 ? completedAt : createdAt;
        return System.currentTimeMillis() - anchor > ttlMillis;
    }

    /** @return 用户是否已请求取消（流水线的取消探针） */
    public boolean isCancelRequested() {
        return cancelRequested.get();
    }

    public String getId() {
        return id;
    }

    public String getOriginalFilename() {
        return originalFilename;
    }

    public Status getStatus() {
        return status;
    }

    public String getStage() {
        return stage;
    }

    public int getProgress() {
        return progress;
    }

    public List<String> getWarnings() {
        return warnings;
    }

    public boolean isNeedsReview() {
        return needsReview;
    }

    public String getError() {
        return error;
    }

    public TranslateResponse getResponse() {
        return response;
    }

    public long getCreatedAt() {
        return createdAt;
    }
}
