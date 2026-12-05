package com.example.demo.apikey;

import com.example.demo.config.ApiKeyProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 调用计量与审计日志服务：每个 Key 的当日配额计数 + 全局调用日志。
 *
 * <p><b>配额计数</b>按「Key id + 自然日」落在内存计数表，每日自动翻新；
 * 计数持久化到 {@code quota-counters.json}，服务重启不会清零配额。
 * 超出当日配额返回 HTTP 429。</p>
 *
 * <p><b>调用日志</b>内存保留最近 N 条（api-key.log-capacity，默认 2 万），
 * 同时按天追加写入 JSONL 文件（{@code usage-YYYYMMDD.log}），供离线审计：
 * 每行一个 JSON 对象，含时间、Key、应用、调用方、接口、状态码、耗时、IP 等字段。</p>
 */
@Component
public class UsageService {

    private static final Logger log = LoggerFactory.getLogger(UsageService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final ApiKeyProperties properties;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Path dir;

    /** keyId -> 当日计数（跨天自动重置）。 */
    private final Map<String, DayCounter> counters = new ConcurrentHashMap<>();

    /** 全局调用日志环形缓冲。 */
    private final Deque<UsageEntry> entries;

    /** 串行化日志写盘（追加 JSONL 一行）。 */
    private final Object logWriteLock = new Object();

    public UsageService(ApiKeyProperties properties,
                        @Value("${apikey.storage-dir:./data/apikey}") String storageDir) {
        this.properties = properties;
        this.dir = Path.of(storageDir);
        this.entries = new ArrayDeque<>(properties.getLogCapacity());
        loadCounters();
    }

    /* ---------------- 配额 ---------------- */

    /**
     * 检查当日配额是否已用尽（不消费）。
     *
     * @throws ApiException 超出配额时 429
     */
    public void checkQuota(ApiKeyRecord record) {
        int quota = record.getDailyQuota();
        if (quota < 0) {
            return;
        }
        DayCounter counter = counters.get(record.getId());
        long used = (counter != null && counter.day.equals(today())) ? counter.count : 0;
        if (used >= quota) {
            throw new com.example.demo.exception.ApiException(
                    "已超出每日调用配额（" + quota + " 次/日），请联系管理员调整或明日重试", 429);
        }
    }

    /**
     * 记一次成功调用：配额 +1、更新 Key 的最近使用信息并持久化计数。
     *
     * @return 消费后当日剩余次数；不限量为 -1
     */
    public long recordSuccess(ApiKeyRecord record, String clientIp) {
        record.setLastUsedAt(System.currentTimeMillis());
        record.setLastUsedIp(clientIp);
        int quota = record.getDailyQuota();
        if (quota < 0) {
            return -1;
        }
        String today = today();
        DayCounter counter = counters.compute(record.getId(), (k, old) -> {
            if (old == null || !old.day.equals(today)) {
                return new DayCounter(today, 1);
            }
            old.count++;
            return old;
        });
        persistCounters();
        return Math.max(quota - counter.count, 0);
    }

    /** @return 该 Key 当日已调用次数（不限量 Key 同样统计展示） */
    public long usedToday(ApiKeyRecord record) {
        DayCounter counter = counters.get(record.getId());
        return (counter != null && counter.day.equals(today())) ? counter.count : 0;
    }

    /* ---------------- 日志 ---------------- */

    /**
     * 记录一次调用（成功或失败均记录），写入内存缓冲与当日 JSONL 文件。
     */
    public void logCall(ApiKeyRecord record, String method, String path, int status,
                        long costMs, String ip, String error) {
        UsageEntry entry = new UsageEntry();
        entry.ts = Instant.now().toString();
        entry.keyId = record.getId();
        entry.appName = record.getAppName();
        entry.callerId = record.getCallerId();
        entry.method = method;
        entry.path = path;
        entry.status = status;
        entry.costMs = costMs;
        entry.ip = ip;
        entry.error = error;

        synchronized (entries) {
            entries.addLast(entry);
            while (entries.size() > properties.getLogCapacity()) {
                entries.pollFirst();
            }
        }
        appendToFile(entry);
    }

    /**
     * 查询调用日志。
     *
     * @param keyId  过滤指定 Key（null 则返回全部）
     * @param limit  最多返回条数（1~1000，默认 100）
     * @return 按时间倒序的日志列表
     */
    public List<UsageEntry> query(String keyId, int limit) {
        int bounded = Math.min(Math.max(limit, 1), 1000);
        synchronized (entries) {
            List<UsageEntry> result = new ArrayList<>(bounded);
            Iterator<UsageEntry> descending = entries.descendingIterator();
            while (descending.hasNext() && result.size() < bounded) {
                UsageEntry entry = descending.next();
                if (keyId == null || keyId.equals(entry.keyId)) {
                    result.add(entry);
                }
            }
            return result;
        }
    }

    /* ---------------- 持久化 ---------------- */

    private String today() {
        return LocalDate.now(ZoneId.systemDefault()).format(DateTimeFormatter.ISO_DATE);
    }

    private void loadCounters() {
        Path file = dir.resolve("quota-counters.json");
        if (!Files.exists(file)) {
            return;
        }
        try {
            Map<String, DayCounter> saved = mapper.readValue(file.toFile(),
                    mapper.getTypeFactory().constructMapType(ConcurrentHashMap.class,
                            String.class, DayCounter.class));
            counters.putAll(saved);
            log.info("[API-Key] 已恢复 {} 个 Key 的配额计数", counters.size());
        } catch (IOException e) {
            log.warn("[API-Key] 配额计数文件读取失败，从 0 开始统计: {}", file, e);
        }
    }

    private void persistCounters() {
        Path file = dir.resolve("quota-counters.json");
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(dir);
            mapper.writeValue(tmp.toFile(), counters);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            log.warn("[API-Key] 配额计数持久化失败: {}", file, e);
        }
    }

    /** 按天追加一行 JSONL，方便按日期归档与离线分析。 */
    private void appendToFile(UsageEntry entry) {
        Path file = dir.resolve("usage-" + LocalDate.now(ZoneId.systemDefault()).format(DAY) + ".log");
        synchronized (logWriteLock) {
            try {
                Files.createDirectories(dir);
                Files.writeString(file,
                        mapper.writeValueAsString(entry) + "\n",
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                log.warn("[API-Key] 调用日志写盘失败: {}", file, e);
            }
        }
    }

    /** 启动时清理 30 天前的旧日志文件（避免磁盘无限增长）。 */
    public void cleanupOldLogs() {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "usage-*.log")) {
            long cutoff = System.currentTimeMillis() - 30L * 24 * 3600 * 1000;
            for (Path file : stream) {
                if (Files.getLastModifiedTime(file).toMillis() < cutoff) {
                    Files.delete(file);
                    log.info("[API-Key] 已清理过期调用日志 {}", file.getFileName());
                }
            }
        } catch (IOException e) {
            log.debug("[API-Key] 调用日志清理跳过: {}", e.getMessage());
        }
    }

    /** 当日计数：day=yyyy-MM-dd，count=已调用次数。 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DayCounter {
        public String day;
        public long count;

        public DayCounter() {
        }

        public DayCounter(String day, long count) {
            this.day = day;
            this.count = count;
        }
    }

    /**
     * 单条调用日志。
     *
     * @param ts       ISO-8601 时间
     * @param keyId    Key id
     * @param appName  所属应用（冗余存储，便于 Key 删除后仍可审计）
     * @param callerId 调用方标识
     * @param method   HTTP 方法
     * @param path     请求路径
     * @param status   响应状态码
     * @param costMs   服务端耗时（毫秒）
     * @param ip       来源 IP
     * @param error    失败原因（成功为 null）
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class UsageEntry {
        public String ts;
        public String keyId;
        public String appName;
        public String callerId;
        public String method;
        public String path;
        public int status;
        public long costMs;
        public String ip;
        public String error;
    }
}
