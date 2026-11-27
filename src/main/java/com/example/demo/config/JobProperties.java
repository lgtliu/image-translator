package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 异步任务配置，对应 {@code image-translation.jobs.*}（方案 3.6 / 表6）。
 *
 * <p>任务化接口（P1-06：21~30 秒无进度）的核心参数：
 * 任务队列用 Spring 自带线程池实现，任务存储用带 TTL 的 ConcurrentHashMap，
 * 不引入任何新的中间件。</p>
 */
@Component
@ConfigurationProperties(prefix = "image-translation.jobs")
public class JobProperties {

    /**
     * 任务接口开关。关闭时 JobController / TranslationJobService 不注册为 Bean，
     * 前端继续走同步 {@code /api/translate} 接口，保持旧行为。
     */
    private boolean enabled = false;

    /** 工作线程数。与 LaMa 会话数保持一致（2），避免 ONNX 原生内存叠加。 */
    private int workers = 2;

    /** 等待队列长度。队列已满时提交任务返回 429（方案 3.9 任务类错误）。 */
    private int queueSize = 32;

    /** 任务结果保留时长（分钟）。超时后查询返回 410。 */
    private int ttlMinutes = 30;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getWorkers() {
        return workers;
    }

    public void setWorkers(int workers) {
        this.workers = workers;
    }

    public int getQueueSize() {
        return queueSize;
    }

    public void setQueueSize(int queueSize) {
        this.queueSize = queueSize;
    }

    public int getTtlMinutes() {
        return ttlMinutes;
    }

    public void setTtlMinutes(int ttlMinutes) {
        this.ttlMinutes = ttlMinutes;
    }
}
