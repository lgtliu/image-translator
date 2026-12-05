package com.example.demo.apikey;

import com.example.demo.config.ApiKeyProperties;
import com.example.demo.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * API Key 业务服务：生成、创建、吊销与打码展示。
 *
 * <p><b>密钥格式：{@code ikt_<43位base64url>}</b>，由 32 字节
 * {@link SecureRandom} 随机数编码而来（约 2^256 空间），前缀便于
 * 泄露排查时在配置/日志中识别本服务密钥。</p>
 *
 * <p><b>只应答一次：</b>完整密钥仅在本服务 {@link #create} 的返回值中出现，
 * 落盘前就转成 SHA-256 哈希；之后所有查询接口只返回打码形式。</p>
 */
@Service
public class ApiKeyService {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyService.class);

    /** 密钥前缀。 */
    public static final String KEY_PREFIX = "ikt_";

    /** 当前开放给 Key 的权限范围集合。 */
    public static final Set<String> SUPPORTED_SCOPES = Set.of("translate");

    private final ApiKeyStore store;
    private final ApiKeyProperties properties;
    private final SecureRandom random = new SecureRandom();

    public ApiKeyService(ApiKeyStore store, ApiKeyProperties properties) {
        this.store = store;
        this.properties = properties;
        properties.warnIfInsecure();
    }

    /**
     * 创建一个新 Key。
     *
     * @param appName    所属应用名（必填，1~64 字符）
     * @param callerId   调用方标识（可选）
     * @param scopes     权限范围（空则默认 translate）
     * @param dailyQuota 每日配额（null 则用 apikey.default-daily-quota）
     * @param description 备注
     * @return 含完整明文密钥的结果，明文密钥此后不可再次获取
     * @throws ApiException 参数非法时 400
     */
    public CreatedKey create(String appName, String callerId, List<String> scopes,
                             Integer dailyQuota, String description) {
        if (appName == null || appName.isBlank()) {
            throw new ApiException("appName（所属应用）为必填项");
        }
        if (appName.length() > 64 || (callerId != null && callerId.length() > 64)) {
            throw new ApiException("appName / callerId 长度不能超过 64 字符");
        }
        List<String> normalized = (scopes == null || scopes.isEmpty())
                ? List.of("translate") : scopes;
        for (String scope : normalized) {
            if (!SUPPORTED_SCOPES.contains(scope.toLowerCase(Locale.ROOT))) {
                throw new ApiException("不支持的权限范围: " + scope + "，可用值: " + SUPPORTED_SCOPES);
            }
        }
        if (dailyQuota != null && dailyQuota == 0) {
            throw new ApiException("dailyQuota 不能为 0（不限量请传 -1 或留空）");
        }

        String rawKey = generate();
        ApiKeyRecord record = new ApiKeyRecord();
        record.setId(UUID.randomUUID().toString().substring(0, 8));
        record.setKeyHash(ApiKeyStore.sha256Hex(rawKey));
        record.setKeyMasked(mask(rawKey));
        record.setAppName(appName.trim());
        record.setCallerId(callerId == null ? "" : callerId.trim());
        record.setScopes(normalized.stream().map(String::toLowerCase).toList());
        record.setDailyQuota(dailyQuota == null ? properties.getDefaultDailyQuota() : dailyQuota);
        record.setDescription(description);
        record.setStatus(ApiKeyRecord.STATUS_ACTIVE);
        record.setCreatedAt(System.currentTimeMillis());
        store.save(record);

        log.info("[API-Key] 创建新密钥 id={} appName={} callerId={} scopes={} dailyQuota={}",
                record.getId(), record.getAppName(), record.getCallerId(),
                record.getScopes(), record.getDailyQuota());
        return new CreatedKey(record.getId(), rawKey, record.getKeyMasked(),
                record.getAppName(), record.getCallerId(), record.getScopes(),
                record.getDailyQuota(), Instant.ofEpochMilli(record.getCreatedAt()).toString());
    }

    /**
     * 吊销 Key（不可逆），吊销后该 Key 的所有调用立即返回 401。
     */
    public ApiKeyRecord revoke(String id) {
        log.info("[API-Key] 吊销密钥 id={}", id);
        return store.revoke(id);
    }

    /** @return 全部 Key 记录（委托给存储层，按创建时间倒序） */
    public List<ApiKeyRecord> listAll() {
        return store.listAll();
    }

    /** 按 id 查找，不存在时抛 404。 */
    public ApiKeyRecord require(String id) {
        return store.require(id);
    }

    /** 生成一个完整的明文密钥：ikt_ + 32 字节随机数的 base64url（无填充）。 */
    public String generate() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return KEY_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 打码展示：保留前缀和首尾各 6/4 位，中间以省略号代替，
     * 既能人工辨认是哪个 Key，又不泄露可用凭据。
     */
    public static String mask(String rawKey) {
        if (rawKey == null || rawKey.length() < 20) {
            return "***";
        }
        return rawKey.substring(0, 9) + "..." + rawKey.substring(rawKey.length() - 4);
    }

    /**
     * 创建成功的返回体：唯一一次携带完整密钥。
     *
     * @param id        Key id（后续管理操作用它）
     * @param key       完整明文密钥（只出现这一次）
     * @param maskedKey 打码形式
     * @param appName   所属应用
     * @param callerId  调用方标识
     * @param scopes    权限范围
     * @param dailyQuota 每日配额
     * @param createdAt ISO-8601 创建时间
     */
    public record CreatedKey(String id, String key, String maskedKey, String appName,
                             String callerId, List<String> scopes, int dailyQuota,
                             String createdAt) {
    }
}
