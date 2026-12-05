package com.example.demo.apikey;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * API Key 持久化实体。
 *
 * <p><b>安全设计：</b>实体中只保存密钥的 SHA-256 哈希（{@link #keyHash}）与
 * 打码后的展示前缀（{@link #keyMasked}），完整密钥只在创建成功的那一刻
 * 返回一次，之后任何接口（含管理接口）都无法再取回——即使数据文件泄露，
 * 攻击者也无法还原出可用密钥。</p>
 *
 * <p>状态机：{@code ACTIVE}（可用）→ {@code REVOKED}（吊销，不可逆）。
 * 吊销后立即失效，不删除记录以便审计。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class ApiKeyRecord {

    public static final String STATUS_ACTIVE = "ACTIVE";
    public static final String STATUS_REVOKED = "REVOKED";

    /** Key 唯一标识（短随机 id），URL 中使用它而不是密钥本体。 */
    private String id;

    /** SHA-256(key) 的十六进制小写形式，鉴权时按此哈希查找。 */
    private String keyHash;

    /** 打码展示形式，如 {@code ikt_Ab3dEf...Xy90}，不含完整密钥。 */
    private String keyMasked;

    /** 绑定的所属应用名称（必填），如「商城App」「ERP系统」。 */
    private String appName;

    /** 调用方标识（可选），如团队、客户或环境标识，便于审计归属。 */
    private String callerId;

    /** 调用权限范围，当前支持 {@code translate}（开放翻译接口）。 */
    private List<String> scopes = new ArrayList<>();

    /** 每日调用次数上限；-1 表示不限量。 */
    private int dailyQuota = -1;

    /** 备注说明。 */
    private String description;

    /** 状态：ACTIVE / REVOKED。 */
    private String status = STATUS_ACTIVE;

    /** 创建时间（epoch 毫秒）。 */
    private long createdAt;

    /** 吊销时间（epoch 毫秒），未吊销为 0。 */
    private long revokedAt = 0;

    /** 最近一次成功调用时间（epoch 毫秒），用于监控闲置 Key。 */
    private long lastUsedAt = 0;

    /** 最近一次成功调用来源 IP。 */
    private String lastUsedIp;

    public ApiKeyRecord() {
    }

    /** @return 是否处于可用状态 */
    public boolean isActive() {
        return STATUS_ACTIVE.equals(status);
    }

    public boolean hasScope(String scope) {
        return scopes != null && scopes.contains(scope);
    }

    /** @return 剩余有效期描述（当前 Key 不设过期时间，长期有效直至吊销） */
    public String createdAtText() {
        return Instant.ofEpochMilli(createdAt).toString();
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getKeyHash() {
        return keyHash;
    }

    public void setKeyHash(String keyHash) {
        this.keyHash = keyHash;
    }

    public String getKeyMasked() {
        return keyMasked;
    }

    public void setKeyMasked(String keyMasked) {
        this.keyMasked = keyMasked;
    }

    public String getAppName() {
        return appName;
    }

    public void setAppName(String appName) {
        this.appName = appName;
    }

    public String getCallerId() {
        return callerId;
    }

    public void setCallerId(String callerId) {
        this.callerId = callerId;
    }

    public List<String> getScopes() {
        return scopes;
    }

    public void setScopes(List<String> scopes) {
        this.scopes = scopes == null ? new ArrayList<>() : scopes;
    }

    public int getDailyQuota() {
        return dailyQuota;
    }

    public void setDailyQuota(int dailyQuota) {
        this.dailyQuota = dailyQuota;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public long getRevokedAt() {
        return revokedAt;
    }

    public void setRevokedAt(long revokedAt) {
        this.revokedAt = revokedAt;
    }

    public long getLastUsedAt() {
        return lastUsedAt;
    }

    public void setLastUsedAt(long lastUsedAt) {
        this.lastUsedAt = lastUsedAt;
    }

    public String getLastUsedIp() {
        return lastUsedIp;
    }

    public void setLastUsedIp(String lastUsedIp) {
        this.lastUsedIp = lastUsedIp;
    }
}
