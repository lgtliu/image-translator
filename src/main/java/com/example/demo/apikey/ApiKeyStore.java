package com.example.demo.apikey;

import com.example.demo.exception.ApiException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * API Key 持久化仓库：内存哈希表 + 单文件 JSON 快照。
 *
 * <p>与项目内 ResultImageStore 等内存态存储保持同一风格——不引入数据库，
 * Key 元数据持久化为 {@code keys.json}（原子写：先写临时文件再 MOVE），
 * 重启时自动加载。</p>
 *
 * <p><b>哈希查找：</b>内存里以 {@code keyHash -> record} 的映射做 O(1) 鉴权，
 * 请求头里的明文密钥先算 SHA-256 再查表，全程不在日志/内存快照中保留明文。</p>
 */
@Component
public class ApiKeyStore {

    private static final Logger log = LoggerFactory.getLogger(ApiKeyStore.class);

    /** Key 明文格式校验：ikt_ 前缀 + 43 位 base64url 字符。 */
    private static final Pattern RAW_KEY_PATTERN = Pattern.compile("^ikt_[A-Za-z0-9_-]{43}$");

    /** id -> 记录 的主索引。 */
    private final Map<String, ApiKeyRecord> byId = new ConcurrentHashMap<>();

    /** keyHash -> 同一条记录 的鉴权索引。 */
    private final Map<String, ApiKeyRecord> byHash = new ConcurrentHashMap<>();

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path file;

    public ApiKeyStore(@Value("${apikey.storage-dir:./data/apikey}") String storageDir) {
        this.file = Path.of(storageDir, "keys.json");
        load();
    }

    /* ---------------- CRUD ---------------- */

    /** 新增一条记录（创建时调用），立即持久化。 */
    public synchronized void save(ApiKeyRecord record) {
        byId.put(record.getId(), record);
        byHash.put(record.getKeyHash(), record);
        persist();
    }

    /**
     * 吊销：只改状态不删除，保留审计痕迹；同步更新两个索引并持久化。
     *
     * @param id Key id
     * @return 吊销后的记录
     * @throws ApiException Key 不存在时 404
     */
    public synchronized ApiKeyRecord revoke(String id) {
        ApiKeyRecord record = byId.get(id);
        if (record == null) {
            throw new ApiException("API Key 不存在: " + id, 404);
        }
        record.setStatus(ApiKeyRecord.STATUS_REVOKED);
        record.setRevokedAt(System.currentTimeMillis());
        persist();
        return record;
    }

    /** @return 全部记录（按创建时间倒序），用于管理端列表展示 */
    public List<ApiKeyRecord> listAll() {
        return byId.values().stream()
                .sorted(Comparator.comparingLong(ApiKeyRecord::getCreatedAt).reversed())
                .toList();
    }

    /**
     * 按 id 查找。
     *
     * @throws ApiException 不存在时 404
     */
    public ApiKeyRecord require(String id) {
        ApiKeyRecord record = byId.get(id);
        if (record == null) {
            throw new ApiException("API Key 不存在: " + id, 404);
        }
        return record;
    }

    /**
     * 鉴权入口：把请求携带的明文密钥转成哈希后查表。
     *
     * @param rawKey 请求头中的完整密钥
     * @return 命中的记录；格式非法或不存在时返回 null（由拦截器统一转 401）
     */
    public ApiKeyRecord findByRawKey(String rawKey) {
        if (rawKey == null || !RAW_KEY_PATTERN.matcher(rawKey).matches()) {
            return null;
        }
        return byHash.get(sha256Hex(rawKey));
    }

    /* ---------------- 持久化 ---------------- */

    private void load() {
        if (!Files.exists(file)) {
            log.info("[API-Key] 未发现存量密钥文件 {}，以空仓库启动", file.toAbsolutePath());
            return;
        }
        try {
            List<ApiKeyRecord> records = mapper.readValue(file.toFile(),
                    new TypeReference<List<ApiKeyRecord>>() {
                    });
            for (ApiKeyRecord record : records) {
                byId.put(record.getId(), record);
                byHash.put(record.getKeyHash(), record);
            }
            log.info("[API-Key] 已从 {} 加载 {} 个密钥记录", file.toAbsolutePath(), records.size());
        } catch (IOException e) {
            throw new UncheckedIOException("[API-Key] 密钥文件加载失败，请人工检查: " + file, e);
        }
    }

    /**
     * 原子写盘：先写同目录临时文件，再 ATOMIC_MOVE 覆盖正式文件，
     * 避免写入中途断电/崩溃导致 keys.json 损坏。
     */
    private void persist() {
        List<ApiKeyRecord> snapshot = new ArrayList<>(byId.values());
        snapshot.sort(Comparator.comparingLong(ApiKeyRecord::getCreatedAt).reversed());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), snapshot);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.error("[API-Key] 密钥快照写入失败: {}", file.toAbsolutePath(), e);
        }
    }

    /**
     * SHA-256 摘要的十六进制小写形式。
     *
     * <p>密钥是 256 位高强度随机值（不是口令），无需 bcrypt 等慢哈希——
     * 攻击者拿到哈希也无法暴力穷举 2^256 的空间，SHA-256 足够且鉴权 O(1)。</p>
     */
    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", e);
        }
    }
}
