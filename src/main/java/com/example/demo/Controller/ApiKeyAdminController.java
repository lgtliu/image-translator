package com.example.demo.controller;

import com.example.demo.apikey.ApiKeyRecord;
import com.example.demo.apikey.ApiKeyService;
import com.example.demo.apikey.UsageService;
import com.example.demo.config.ApiKeyProperties;
import com.example.demo.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * API Key 管理接口（{@code /api/admin/keys**}）。
 *
 * <p><b>鉴权方式：</b>请求头 {@code X-Admin-Token} 必须等于配置项
 * {@code apikey.admin-token}（服务端常量时间比较，防时序攻击）。
 * 该令牌只用于运维侧管理（建 Key / 吊销 / 查日志），
 * 与第三方调用方持有的 API Key 是两套凭据，切勿下发给外部调用方。</p>
 *
 * <p>管理接口返回的密钥一律为打码形式；完整密钥只在创建响应中出现一次。</p>
 */
@RestController
@RequestMapping("/api/admin/keys")
public class ApiKeyAdminController {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyAdminController.class);

    private final ApiKeyService keyService;
    private final UsageService usageService;
    private final ApiKeyProperties properties;

    public ApiKeyAdminController(ApiKeyService keyService, UsageService usageService,
                                 ApiKeyProperties properties) {
        this.keyService = keyService;
        this.usageService = usageService;
        this.properties = properties;
    }

    /**
     * 创建请求体。
     *
     * @param appName     所属应用名（必填）
     * @param callerId    调用方标识（可选）
     * @param scopes      权限范围（可选，默认 translate）
     * @param dailyQuota  每日调用上限（可选；-1 不限量，null 用全局默认）
     * @param description 备注说明
     */
    public record CreateKeyRequest(String appName, String callerId, List<String> scopes,
                                   Integer dailyQuota, String description) {
    }

    /**
     * 创建新 Key。
     *
     * <p><b>响应中的 {@code key} 字段是完整明文密钥，仅此一次</b>——
     * 立即安全保存到调用方的密钥管理设施（如 Vault / KMS），之后无法再查看。</p>
     */
    @PostMapping
    public ApiKeyService.CreatedKey create(@RequestBody CreateKeyRequest body,
                                           @RequestHeader(value = "X-Admin-Token", required = false)
                                           String adminToken) {
        requireAdmin(adminToken);
        ApiKeyService.CreatedKey created = keyService.create(
                body.appName(), body.callerId(), body.scopes(),
                body.dailyQuota(), body.description());
        log.info("[API-Key] 管理接口创建密钥 id={} appName={}", created.id(), created.appName());
        return created;
    }

    /** 列出全部 Key（打码形式，含状态与当日用量）。 */
    @GetMapping
    public Map<String, Object> list(@RequestHeader(value = "X-Admin-Token", required = false)
                                    String adminToken) {
        requireAdmin(adminToken);
        List<Map<String, Object>> items = keyService.listAll().stream()
                .map(this::view)
                .toList();
        return Map.of("total", items.size(), "keys", items);
    }

    /** 查看单个 Key 详情（打码形式 + 当日用量）。 */
    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable String id,
                                      @RequestHeader(value = "X-Admin-Token", required = false)
                                      String adminToken) {
        requireAdmin(adminToken);
        return view(keyService.require(id));
    }

    /**
     * 吊销 Key（不可逆）。吊销后第三方调用立即返回 401。
     */
    @PostMapping("/{id}/revoke")
    public Map<String, Object> revoke(@PathVariable String id,
                                      @RequestHeader(value = "X-Admin-Token", required = false)
                                      String adminToken) {
        requireAdmin(adminToken);
        ApiKeyRecord record = keyService.revoke(id);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", record.getId());
        body.put("status", record.getStatus());
        body.put("revokedAt", Instant.ofEpochMilli(record.getRevokedAt()).toString());
        body.put("message", "该 API Key 已吊销，调用将立即返回 401");
        return body;
    }

    /**
     * 查询指定 Key 的调用日志（按时间倒序）。
     *
     * @param limit 最多返回条数（默认 100，上限 1000）
     */
    @GetMapping("/{id}/logs")
    public Map<String, Object> logs(@PathVariable String id,
                                    @RequestParam(value = "limit", defaultValue = "100") int limit,
                                    @RequestHeader(value = "X-Admin-Token", required = false)
                                    String adminToken) {
        requireAdmin(adminToken);
        ApiKeyRecord record = keyService.require(id);
        List<UsageService.UsageEntry> logs = usageService.query(record.getId(), limit);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("keyId", record.getId());
        body.put("appName", record.getAppName());
        body.put("count", logs.size());
        body.put("logs", logs);
        return body;
    }

    /**
     * 查询全部调用日志（全局审计视角）。
     */
    @GetMapping("/logs")
    public Map<String, Object> allLogs(@RequestParam(value = "limit", defaultValue = "100") int limit,
                                       @RequestHeader(value = "X-Admin-Token", required = false)
                                       String adminToken) {
        requireAdmin(adminToken);
        List<UsageService.UsageEntry> logs = usageService.query(null, limit);
        return Map.of("count", logs.size(), "logs", logs);
    }

    /* ---------------- 内部辅助 ---------------- */

    /** 管理令牌校验：常量时间比较 + 空令牌直接禁用。 */
    private void requireAdmin(String token) {
        if (properties.getAdminToken() == null || properties.getAdminToken().isBlank()) {
            throw new ApiException("管理接口未启用：请先配置 apikey.admin-token", 503);
        }
        if (token == null || !constantTimeEquals(token.trim(), properties.getAdminToken())) {
            throw new ApiException("管理令牌无效", 401);
        }
    }

    /** 常量时间字符串比较，避免逐字符短路造成的时序侧信道。 */
    private boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    /** 组装对外安全的 Key 视图：绝不包含 keyHash / 明文密钥。 */
    private Map<String, Object> view(ApiKeyRecord record) {
        long used = usageService.usedToday(record);
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", record.getId());
        view.put("maskedKey", record.getKeyMasked());
        view.put("appName", record.getAppName());
        view.put("callerId", record.getCallerId());
        view.put("scopes", record.getScopes());
        view.put("dailyQuota", record.getDailyQuota());
        view.put("usedToday", used);
        view.put("remaining", record.getDailyQuota() < 0 ? -1
                : Math.max(record.getDailyQuota() - used, 0));
        view.put("status", record.getStatus());
        view.put("createdAt", Instant.ofEpochMilli(record.getCreatedAt()).toString());
        if (record.getRevokedAt() > 0) {
            view.put("revokedAt", Instant.ofEpochMilli(record.getRevokedAt()).toString());
        }
        if (record.getLastUsedAt() > 0) {
            view.put("lastUsedAt", Instant.ofEpochMilli(record.getLastUsedAt()).toString());
            view.put("lastUsedIp", record.getLastUsedIp());
        }
        view.put("description", record.getDescription());
        return view;
    }
}
