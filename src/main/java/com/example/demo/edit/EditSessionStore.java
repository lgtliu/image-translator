package com.example.demo.edit;

import com.example.demo.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 可编辑会话仓库：一次翻译对应一份「擦除后的底图 + 文本块」。
 *
 * <p>底图是擦除原文、尚未绘制译文的那张图。用户每次修改译文或字号，
 * 服务端都在底图上重画一遍再编码成新图，所以编辑不会叠加、也不会把字迹印死。</p>
 *
 * <p>只存 PNG 字节而不存 {@code BufferedImage}：底图解码后是 4B/px 的整图对象，
 * 16 条会话同时驻留会吃掉几百 MB 堆；存 PNG 字节后单条约 1~4MB，
 * 编辑请求需要时才解码，用完即回收。</p>
 */
@Service
public class EditSessionStore {

    private static final Logger log = LoggerFactory.getLogger(EditSessionStore.class);

    /** 会话保留时长：30 分钟，与结果图仓库、异步任务 TTL 对齐。 */
    private static final long TTL_MILLIS = 30 * 60 * 1000L;

    /** 会话上限：每条约 1~4MB PNG，超出时淘汰最旧会话。 */
    private static final int MAX_ENTRIES = 16;

    /**
     * 一次可编辑会话。
     *
     * @param id         会话 id（同时作为编辑接口的路径参数）
     * @param basePng    擦除后、未绘制译文的底图 PNG 字节
     * @param width      图片宽度（原图坐标）
     * @param height     图片高度
     * @param targetLang 目标语言，重绘时据此选择字体
     * @param blocks     文本块（含坐标、译文、字号、颜色）
     * @param createdAt  写入时间，用于 TTL 判定
     */
    public record Session(String id, byte[] basePng, int width, int height,
                          String targetLang, List<EditableBlock> blocks, long createdAt) {

        boolean expired() {
            return System.currentTimeMillis() - createdAt > TTL_MILLIS;
        }

        Session withBlocks(List<EditableBlock> next) {
            return new Session(id, basePng, width, height, targetLang, List.copyOf(next), createdAt);
        }
    }

    private final Map<String, Session> store = new ConcurrentHashMap<>();

    /**
     * 新建会话。
     *
     * @param basePng    擦除后的底图 PNG
     * @param width      图片宽度
     * @param height     图片高度
     * @param targetLang 目标语言
     * @param blocks     文本块
     * @return 已登记的会话（含 id）
     */
    public Session create(byte[] basePng, int width, int height, String targetLang,
                          List<EditableBlock> blocks) {
        purge();
        String id = UUID.randomUUID().toString();
        Session session = new Session(id, basePng, width, height, targetLang,
                List.copyOf(blocks), System.currentTimeMillis());
        store.put(id, session);
        evictIfNeeded();
        return session;
    }

    /**
     * 取回会话。
     *
     * @param id 会话 id
     * @return 会话
     * @throws ApiException 不存在 404、已过期 410
     */
    public Session get(String id) {
        purge();
        Session session = id == null ? null : store.get(id);
        if (session == null) {
            throw new ApiException("可编辑会话不存在或已被清理", 404);
        }
        if (session.expired()) {
            store.remove(id);
            throw new ApiException("可编辑会话已过期（仅保留 30 分钟）", 410);
        }
        return session;
    }

    /**
     * 用重绘后的块替换会话中的块（字号会被回写为实际值）。
     *
     * @param id     会话 id
     * @param blocks 新块列表
     * @return 更新后的会话
     */
    public Session updateBlocks(String id, List<EditableBlock> blocks) {
        Session session = get(id);
        Session next = session.withBlocks(blocks);
        store.put(id, next);
        return next;
    }

    /** 清理过期条目；存取时顺带执行，无后台线程。 */
    private void purge() {
        for (Map.Entry<String, Session> e : store.entrySet()) {
            if (e.getValue().expired()) {
                store.remove(e.getKey());
            }
        }
    }

    /** 超出上限时淘汰最旧会话，防止内存无限增长。 */
    private void evictIfNeeded() {
        while (store.size() > MAX_ENTRIES) {
            String oldest = null;
            long oldestAt = Long.MAX_VALUE;
            for (Map.Entry<String, Session> e : store.entrySet()) {
                if (e.getValue().createdAt() < oldestAt) {
                    oldestAt = e.getValue().createdAt();
                    oldest = e.getKey();
                }
            }
            if (oldest == null) {
                break;
            }
            store.remove(oldest);
            log.info("可编辑会话超限，淘汰最旧一条：{}", oldest);
        }
    }
}
