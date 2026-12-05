package com.example.demo.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * API Key 开放接口配置，对应 {@code apikey.*}。
 *
 * <p>开放接口（{@code /api/open/**}）与管理接口（{@code /api/admin/keys**}）
 * 的开关、密钥安全、默认配额与调用日志保留策略均在此配置。
 * 密钥本体不落库：存储的是 SHA-256 哈希，配置里也不保存任何完整密钥。</p>
 */
@Component
@ConfigurationProperties(prefix = "apikey")
public class ApiKeyProperties {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyProperties.class);

    /** 开放接口总开关。关闭时 {@code /api/open/**} 一律返回 404 风格的错误。 */
    private boolean enabled = true;

    /** Key 数据与调用日志的持久化目录（相对工作目录）。 */
    private String storageDir = "./data/apikey";

    /**
     * 管理接口令牌（请求头 {@code X-Admin-Token}）。
     * 必须在部署时修改；保持默认值时启动会打印警告。
     */
    private String adminToken = "";

    /** 新建 Key 的默认每日调用配额；-1 表示不限量。 */
    private int defaultDailyQuota = 100;

    /** 内存中保留的调用日志条数上限（全局限流，防止大流量撑爆堆）。 */
    private int logCapacity = 20000;

    /** 单次 imageUrl 下载的字节上限。 */
    private long maxUrlImageBytes = 10L * 1024 * 1024;

    /** imageUrl 下载超时（毫秒）。 */
    private long urlDownloadTimeoutMs = 15000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getStorageDir() {
        return storageDir;
    }

    public void setStorageDir(String storageDir) {
        this.storageDir = storageDir;
    }

    public String getAdminToken() {
        return adminToken;
    }

    public void setAdminToken(String adminToken) {
        this.adminToken = adminToken;
    }

    public int getDefaultDailyQuota() {
        return defaultDailyQuota;
    }

    public void setDefaultDailyQuota(int defaultDailyQuota) {
        this.defaultDailyQuota = defaultDailyQuota;
    }

    public int getLogCapacity() {
        return logCapacity;
    }

    public void setLogCapacity(int logCapacity) {
        this.logCapacity = logCapacity;
    }

    public long getMaxUrlImageBytes() {
        return maxUrlImageBytes;
    }

    public void setMaxUrlImageBytes(long maxUrlImageBytes) {
        this.maxUrlImageBytes = maxUrlImageBytes;
    }

    public long getUrlDownloadTimeoutMs() {
        return urlDownloadTimeoutMs;
    }

    public void setUrlDownloadTimeoutMs(long urlDownloadTimeoutMs) {
        this.urlDownloadTimeoutMs = urlDownloadTimeoutMs;
    }

    /** 启动时自检：管理令牌为空或等于演示值时给出醒目警告。 */
    public void warnIfInsecure() {
        if (adminToken == null || adminToken.isBlank()) {
            log.warn("[API-Key] 未配置 apikey.admin-token，管理接口 /api/admin/keys 已禁用。"
                    + "请在部署时设置强随机令牌。");
        } else if (adminToken.length() < 16) {
            log.warn("[API-Key] apikey.admin-token 过短（{} 位），建议 32 位以上随机字符串。", adminToken.length());
        }
    }
}
