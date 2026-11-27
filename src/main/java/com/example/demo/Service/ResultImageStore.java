package com.example.demo.service;

import com.example.demo.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 翻译结果图仓库（内存优化 P0-3）。
 *
 * <p>响应不再携带 Base64 Data URL（同一张图在堆里出现 PNG 字节 + Base64 字符串 +
 * JSON 序列化缓冲共 3 份），改为流水线把结果 PNG 字节编码一次后存入本仓库，
 * 响应体只带 {@code /api/translate/{resultId}/image} 下载地址，
 * 前端用 {@code <img src>} / {@code fetch().blob()} 直接访问。</p>
 *
 * <p>仓库为带 TTL 的有界 {@link ConcurrentHashMap}：结果保留 30 分钟（与异步任务
 * TTL 一致），写入时顺带清理过期项并限制总条数，防止内存无限增长。</p>
 */
@Service
public class ResultImageStore {

    private static final Logger log = LoggerFactory.getLogger(ResultImageStore.class);

    /** 结果保留时长（毫秒）：30 分钟，与异步任务 TTL 对齐。 */
    private static final long TTL_MILLIS = 30 * 60 * 1000L;

    /** 仓库最大条目数：按 2 个并发 × 平均驻留时间估算，超出时淘汰最旧结果。 */
    private static final int MAX_ENTRIES = 64;

    /** 仓库条目：PNG 字节 + 写入时间。 */
    private record Entry(byte[] png, long createdAt) {
        boolean expired() {
            return System.currentTimeMillis() - createdAt > TTL_MILLIS;
        }
    }

    private final Map<String, Entry> store = new ConcurrentHashMap<>();

    /**
     * 存入一张结果图。
     *
     * @param png PNG 编码后的图片字节（调用方编码一次，仓库直接持有，不再复制）
     * @return 结果 id，可用于拼接下载地址
     */
    public String put(byte[] png) {
        purge();
        String id = UUID.randomUUID().toString();
        store.put(id, new Entry(png, System.currentTimeMillis()));
        // 超限时淘汰最旧的已存结果（简单遍历即可，条目数有限）
        while (store.size() > MAX_ENTRIES) {
            String oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, Entry> e : store.entrySet()) {
                if (e.getValue().createdAt() < oldestAt) {
                    oldestAt = e.getValue().createdAt();
                    oldest = e.getKey();
                }
            }
            if (oldest == null || store.size() <= MAX_ENTRIES) {
                break;
            }
            store.remove(oldest);
        }
        return id;
    }

    /** 拼接下载地址（响应体 {@code image} 字段的新语义）。 */
    public String url(String id) {
        return "/api/translate/" + id + "/image";
    }

    /**
     * 取回结果图字节。
     *
     * @param id 结果 id
     * @return PNG 字节
     * @throws ApiException 不存在 404、已过期 410（与任务类错误口径一致）
     */
    public byte[] get(String id) {
        purge();
        Entry entry = id == null ? null : store.get(id);
        if (entry == null) {
            throw new ApiException("结果图片不存在或已被清理", 404);
        }
        if (entry.expired()) {
            store.remove(id);
            throw new ApiException("结果图片已过期（仅保留有限时长）", 410);
        }
        return entry.png();
    }

    /** 清理过期条目；存取时顺带执行，无需后台线程。 */
    private void purge() {
        for (Map.Entry<String, Entry> e : store.entrySet()) {
            if (e.getValue().expired()) {
                store.remove(e.getKey());
            }
        }
        if (log.isDebugEnabled()) {
            log.debug("结果图仓库当前 {} 条", store.size());
        }
    }
}
