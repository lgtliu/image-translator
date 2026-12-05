package com.example.demo.inpaint;

import com.example.demo.config.LamaProperties;
import com.example.demo.service.InpaintQualityAuditor;
import com.example.demo.service.LamaInpaintService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 擦除门禁（方案 3.2 / 阶段1，开关 {@code image-translation.lama.gate}）。
 *
 * <p>核心原则：<b>先验收、再择优、保证出译文</b>。流程为：</p>
 * <ol>
 *   <li>第一遍 LaMa 修复全部擦除框（精准笔画 mask，背景纹理不参与重绘）；</li>
 *   <li>逐块计算两项指标：<b>笔画残留率</b>（S5，只评价被改动的像素）与
 *       <b>残存笔画比例</b>（直接比较原图/擦除结果，连掩膜漏掉、整块没擦的文字也能识别）；</li>
 *   <li>任一指标超阈值的块列为待优化，逐轮加大 mask 半径并外扩擦除框重擦（{@code max-retry} 轮）；</li>
 *   <li><b>逐块择优</b>：每轮只把变干净的块贴回结果图；</li>
 *   <li>终判仍超阈值：接受择优结果、给出 needsReview 告警，<b>但不再回贴原图、
 *       不跳过译文绘制</b>——译文会覆盖在残留笔画之上，用户能看到翻译结果。</li>
 * </ol>
 *
 * <p>与旧版「擦不干净就不画」的区别：旧策略最坏结果是整块没翻译（用户看到
 * 「译文图 = 原图」），新策略保证每个识别到的文字块都有译文，把质量问题
 * 降级为可感知的复核告警。</p>
 */
@Service
public class InpaintGate {

    private static final Logger log = LoggerFactory.getLogger(InpaintGate.class);

    /** 二次修复时每轮把擦除框外扩的像素数（用于吃掉框外辉光/投影）。 */
    private static final int RETRY_BOX_EXPAND = 2;

    /** 判定原图「有笔画」的灰度对比度阈值。 */
    private static final int INK_CONTRAST = 40;

    /** 判定原图「笔画边缘」的局部梯度阈值：纹理渐变远低于它。 */
    private static final int INK_EDGE = 30;

    /** 擦除后仍判为「笔画还在」的对比度 / 梯度阈值（比原图判据宽松）。 */
    private static final int INK_RESIDUAL_CONTRAST = 22;
    private static final int INK_RESIDUAL_EDGE = 18;

    private final InpaintQualityAuditor auditor;
    private final LamaProperties properties;

    /** 擦除执行器接缝：生产环境绑定 {@link LamaInpaintService#inpaint}，单测可注入桩。 */
    @FunctionalInterface
    public interface Engine {
        BufferedImage erase(BufferedImage source, List<Rectangle> boxes, int extraDilation);
    }

    private final Engine engine;

    /** refine 路径开关与引用：用于导出擦除器实际重绘掩膜，供损伤检测区分计划内改动与越界。 */
    private final boolean refinePath;
    private final RefinedEraser refineEraser;

    /** 生产构造器：绑定真实擦除引擎（多构造器场景需显式标注，否则 Spring 无法选择）。
     *
     * <p>细化引擎开启时走 {@link RefinedEraser}（原生分辨率窗口 + 三路策略 + 色调调和），
     * 关闭时保持旧行为（整图缩放桶 + LaMa + 色块降级），便于 A/B 回归。</p>
     */
    @org.springframework.beans.factory.annotation.Autowired
    public InpaintGate(LamaInpaintService lama, RefinedEraser refinedEraser,
                       com.example.demo.config.RefineProperties refineProperties,
                       InpaintQualityAuditor auditor,
                       LamaProperties properties) {
        // 两条分支都必须消费 extraDilation：refine v9 走三参重载把额外膨胀计入
        // maskGrow，旧 bucket 路径走 lama.inpaint 的同名参数。此前 refine 分支
        // 误调两参方法丢掉该值，导致二次修复与首遍算出同一张图、永远救不回残留块。
        this((source, boxes, extraDilation) -> refineProperties.isEnabled()
                        ? refinedEraser.erase(source, boxes, extraDilation)
                        : lama.inpaint(source, boxes, extraDilation),
                auditor, properties, refineProperties.isEnabled(), refinedEraser);
    }

    InpaintGate(Engine engine, InpaintQualityAuditor auditor, LamaProperties properties) {
        this(engine, auditor, properties, false, null);
    }

    /** 唯一赋值点：final 字段只在最底层构造器里写一次，供上面两个构造器委托。 */
    private InpaintGate(Engine engine, InpaintQualityAuditor auditor, LamaProperties properties,
                        boolean refinePath, RefinedEraser refineEraser) {
        this.engine = engine;
        this.auditor = auditor;
        this.properties = properties;
        this.refinePath = refinePath;
        this.refineEraser = refineEraser;
    }

    /**
     * 擦除全部文本框并执行门禁验收。
     *
     * @param source 原图
     * @param boxes  擦除框（原图坐标，已裁剪到图片边界）
     * @return 擦除报告：图片、逐块 skip 标记、告警与复核列表
     */
    public InpaintReport erase(BufferedImage source, List<Rectangle> boxes) {
        double threshold = properties.getResidualThreshold();
        double inkThreshold = properties.getInkResidualThreshold();
        Rectangle bounds = new Rectangle(0, 0, source.getWidth(), source.getHeight());
        int w = source.getWidth();
        int h = source.getHeight();

        // refine 路径导出实际重绘掩膜（所有框计划改动的并集），供损伤检测豁免计划内改动
        byte[] eraseMask = refinePath ? new byte[w * h] : null;
        BufferedImage result = refinePath
                ? refineEraser.erase(source, boxes, 0, eraseMask)
                : engine.erase(source, boxes, 0);
        InpaintQualityAuditor.Report audit = auditor.audit(result, boxes, bounds);

        int n = boxes.size();
        double[] bestRatio = new double[n];
        double[] bestInk = new double[n];
        List<Integer> dirty = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Rectangle box = boxes.get(i).intersection(bounds);
            bestRatio[i] = residualRatio(source, result, box);
            bestInk[i] = inkResidualRatio(source, result, box);
            boolean suspicious = audit.suspicious().contains(box);
            if (!isClean(bestRatio[i], bestInk[i], threshold, inkThreshold)) {
                dirty.add(i);
                log.info("擦除门禁：块 {} 首遍残留率 {}，残存笔画 {}{}（二次优化）", i,
                        String.format("%.3f", bestRatio[i]), String.format("%.3f", bestInk[i]),
                        suspicious ? "，纹理可疑" : "");
            } else if (suspicious) {
                log.info("擦除门禁：块 {} 残留率 {}，残存笔画 {}，纹理可疑但不重擦（仅提示复核）", i,
                        String.format("%.3f", bestRatio[i]), String.format("%.3f", bestInk[i]));
            }
        }

        int attempts = Math.max(0, properties.getMaxRetry());
        int retryCount = 0;
        for (int attempt = 1; attempt <= attempts && !dirty.isEmpty(); attempt++) {
            List<Rectangle> retryBoxes = new ArrayList<>(dirty.size());
            for (int i : dirty) {
                Rectangle box = boxes.get(i).intersection(bounds);
                // 每轮把擦除框向外多放一点：掩膜漏掉的往往正是框外那圈辉光/投影
                int pad = RETRY_BOX_EXPAND * attempt;
                retryBoxes.add(new Rectangle(box.x - pad, box.y - pad,
                        box.width + pad * 2, box.height + pad * 2).intersection(bounds));
            }
            try {
                byte[] retryMask = refinePath ? new byte[w * h] : null;
                BufferedImage second = refinePath
                        ? refineEraser.erase(source, retryBoxes, attempt, retryMask)
                        : engine.erase(source, retryBoxes, attempt);
                retryCount++;
                List<Integer> stillDirty = new ArrayList<>();
                for (int k = 0; k < dirty.size(); k++) {
                    int i = dirty.get(k);
                    Rectangle box = boxes.get(i).intersection(bounds);
                    double ratio = residualRatio(source, second, box);
                    double ink = inkResidualRatio(source, second, box);
                    double bestScore = bestRatio[i] + bestInk[i];
                    if (ratio + ink + 1e-6 < bestScore) {
                        // 逐块择优：把这一块（含外扩范围，吃掉框外辉光）贴回结果图
                        paste(result, second, List.of(retryBoxes.get(k)));
                        if (eraseMask != null && retryMask != null) {
                            orRegion(eraseMask, retryMask, retryBoxes.get(k), w);
                        }
                        bestRatio[i] = ratio;
                        bestInk[i] = ink;
                    }
                    if (!isClean(bestRatio[i], bestInk[i], threshold, inkThreshold)) {
                        stillDirty.add(i);
                    }
                }
                dirty = stillDirty;
            } catch (Exception e) {
                log.warn("擦除门禁第 {} 轮二次修复失败，沿用当前结果：{}", attempt, e.getMessage());
                break;
            }
        }

        boolean[] skip = new boolean[boxes.size()];   // 新策略下恒为 false：译文必须绘制
        List<Rectangle> needsReview = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (isClean(bestRatio[i], bestInk[i], threshold, inkThreshold)) {
                continue;
            }
            Rectangle box = boxes.get(i).intersection(bounds);
            needsReview.add(box);
            warnings.add("inpaint:needsReview@" + box.x + "," + box.y);
            log.warn("擦除门禁：块 {} 择优后残留率 {}，残存笔画 {}，保留擦除结果并绘制译文（需复核）",
                    i, String.format("%.3f", bestRatio[i]), String.format("%.3f", bestInk[i]));
        }

        return new InpaintReport(result, skip, warnings, retryCount, needsReview, eraseMask);
    }

    /** 区域内把 retryMask 置进总掩膜（坐标对齐 w×h）。 */
    private static void orRegion(byte[] dst, byte[] src, Rectangle area, int w) {
        for (int y = Math.max(0, area.y); y < area.y + area.height; y++) {
            for (int x = Math.max(0, area.x); x < area.x + area.width; x++) {
                if (src[y * w + x] != 0) {
                    dst[y * w + x] = 1;
                }
            }
        }
    }

    /** 两项残留指标都在阈值内才算擦干净。 */
    private static boolean isClean(double ratio, double ink, double ratioThreshold, double inkThreshold) {
        return ratio <= ratioThreshold && ink <= inkThreshold;
    }

    /** 判定「像素被修复改动过」的灰度差阈值。 */
    private static final int CHANGED_DELTA = 12;
    /** 参考底色采样半径：取笔画周围未被修复的真实背景像素。 */
    private static final int BACKGROUND_RADIUS = 8;
    /** 修复后灰度与该背景已经非常接近时直接判定为擦干净。 */
    private static final int CLEAN_DELTA = 20;

    /**
     * 方案 3.2 / S5 的残影评分（0=擦干净，1=完全没擦）。
     *
     * <p><b>为什么重写：</b>旧实现用「框内与全局中位灰度差 ≥18 的像素数」在修复前后做比，
     * 在照片/渐变背景上把纹理像素也统计成笔画：LaMa 笔画级修复后纹理仍在，
     * 实测保留率出现 1.1~2.0（超过 1），导致复杂背景图片的所有文字块被误判为
     * 擦除失败、回贴原图，最终页面上的译文图片与原文一模一样。</p>
     *
     * <p><b>新口径：</b></p>
     * <ol>
     *   <li>只把修复前后灰度差 ≥ {@link #CHANGED_DELTA} 的像素视为「笔画区域」，
     *       未改动的背景/纹理像素不参与评分；</li>
     *   <li>对每个笔画像素，在它周围取<b>未被修复</b>的像素灰度作为真实背景（避开
     *       「在白字内部取局部均值仍是白字」的陷阱）；</li>
     *   <li>修复后与该背景的距离比修复前缩短一半以上，或已经很接近背景，判为擦除成功。</li>
     * </ol>
     * 这样既保留「擦不干净就不画」的保护，也不会因照片背景复杂而全盘误判。
     *
     * @return 残留率 0~1；没有任何像素被改动时返回 1（视为未擦除）
     */
    public static double residualRatio(BufferedImage before, BufferedImage after, Rectangle box) {
        Rectangle area = box.intersection(new Rectangle(0, 0,
                before.getWidth(), before.getHeight()));
        if (area.width < 3 || area.height < 3) {
            return 0;
        }
        int w = area.width;
        int globalBg = medianGray(before, area);
        boolean[] changedMask = new boolean[w * area.height];
        int changed = 0;
        // 第一遍：标记真正被修复改动的像素（笔画），背景纹理一动不动不参与评分
        for (int y = area.y; y < area.y + area.height; y++) {
            for (int x = area.x; x < area.x + w; x++) {
                int b = gray(before.getRGB(x, y));
                int a = gray(after.getRGB(x, y));
                if (Math.abs(a - b) >= CHANGED_DELTA) {
                    changedMask[(y - area.y) * w + (x - area.x)] = true;
                    changed++;
                }
            }
        }
        if (changed == 0) {
            return 1.0;   // 一个像素都没改：擦除根本没生效
        }
        // 第二遍：以周围未改动像素为真实背景，检查修复后是否明显更接近背景
        int clean = 0;
        for (int y = area.y; y < area.y + area.height; y++) {
            for (int x = area.x; x < area.x + w; x++) {
                if (!changedMask[(y - area.y) * w + (x - area.x)]) {
                    continue;
                }
                long sum = 0;
                int count = 0;
                int y0 = Math.max(area.y, y - BACKGROUND_RADIUS);
                int y1 = Math.min(area.y + area.height - 1, y + BACKGROUND_RADIUS);
                int x0 = Math.max(area.x, x - BACKGROUND_RADIUS);
                int x1 = Math.min(area.x + w - 1, x + BACKGROUND_RADIUS);
                for (int yy = y0; yy <= y1; yy++) {
                    for (int xx = x0; xx <= x1; xx++) {
                        if (!changedMask[(yy - area.y) * w + (xx - area.x)]) {
                            sum += gray(after.getRGB(xx, yy));
                            count++;
                        }
                    }
                }
                // 邻域全是笔画（超大字）时退回框内全局底色
                int background = count == 0 ? globalBg : (int) (sum / count);
                int beforeDist = Math.abs(gray(before.getRGB(x, y)) - background);
                int afterDist = Math.abs(gray(after.getRGB(x, y)) - background);
                if (afterDist < CLEAN_DELTA || afterDist * 2 < beforeDist) {
                    clean++;
                }
            }
        }
        return 1.0 - clean / (double) changed;
    }

    /**
     * 框内「残存笔画」比例：直接比较原图与擦除结果，检测掩膜漏掉、整块未擦的文字。
     *
     * <p>与 {@link #residualRatio} 互补：残留率只评价「被修复改动过」的像素，
     * 掩膜没盖住的整段文字它完全看不到；本方法先在原图里找笔画（少数极性 +
     * 足够强的局部梯度），再看擦除结果中同一批像素是否仍然保持同向高对比，
     * 因此「一个字都没动」的块返回 1，正常擦除返回接近 0。</p>
     *
     * <p>照片纹理的渐变色带虽然整体偏亮，但局部梯度很小，不会进入笔画种子；
     * 面积过小的连通域也会被过滤，避免把孤立噪点当成残留文字。</p>
     *
     * @return 0~1，1 表示笔画原样保留
     */
    public static double inkResidualRatio(BufferedImage before, BufferedImage after, Rectangle box) {
        Rectangle area = box.intersection(new Rectangle(0, 0,
                Math.min(before.getWidth(), after.getWidth()),
                Math.min(before.getHeight(), after.getHeight())));
        if (area.width < 8 || area.height < 8) {
            return 0;
        }
        int step = Math.max(1, (int) Math.round(Math.sqrt((double) area.width * area.height / 16000.0)));
        int sw = (area.width + step - 1) / step;
        int sh = (area.height + step - 1) / step;
        int total = sw * sh;
        int[] beforeGray = new int[total];
        int[] afterGray = new int[total];
        int[] beforeEdge = new int[total];
        int[] afterEdge = new int[total];
        for (int gy = 0; gy < sh; gy++) {
            int y = area.y + Math.min(area.height - 1, gy * step);
            for (int gx = 0; gx < sw; gx++) {
                int x = area.x + Math.min(area.width - 1, gx * step);
                int i = gy * sw + gx;
                beforeGray[i] = gray(before.getRGB(x, y));
                afterGray[i] = gray(after.getRGB(x, y));
                beforeEdge[i] = localEdge(before, x, y);
                afterEdge[i] = localEdge(after, x, y);
            }
        }
        int bgBefore = medianGray(beforeGray);
        int bgAfter = medianGray(afterGray);

        // 笔画是框内的「少数极性」：白字压暗底取亮侧，黑字压亮底取暗侧
        int bright = 0;
        int dark = 0;
        for (int i = 0; i < total; i++) {
            if (beforeGray[i] - bgBefore >= INK_CONTRAST) bright++;
            else if (bgBefore - beforeGray[i] >= INK_CONTRAST) dark++;
        }
        double brightFrac = bright / (double) total;
        double darkFrac = dark / (double) total;
        if (brightFrac < 0.005 && darkFrac < 0.005) {
            return 0;
        }
        // 两侧都占到大面积：整块是照片/复杂纹理，没有单一墨色极性，放弃判定
        if (brightFrac >= 0.35 && darkFrac >= 0.35) {
            return 0;
        }
        boolean brightInk;
        if (brightFrac < 0.005) {
            brightInk = false;
        } else if (darkFrac < 0.005) {
            brightInk = true;
        } else if (brightFrac >= 0.35) {
            brightInk = false;
        } else if (darkFrac >= 0.35) {
            brightInk = true;
        } else {
            brightInk = brightFrac <= darkFrac;
        }
        if (brightInk ? brightFrac < 0.005 : darkFrac < 0.005) {
            return 0;
        }

        boolean[] ink = new boolean[total];
        int inkCount = 0;
        for (int i = 0; i < total; i++) {
            int contrast = brightInk ? beforeGray[i] - bgBefore : bgBefore - beforeGray[i];
            // 渐变纹理的对比度可能很高，但边缘梯度很小；两个条件同时满足才是笔画
            if (contrast >= INK_CONTRAST && beforeEdge[i] >= INK_EDGE) {
                ink[i] = true;
                inkCount++;
            }
        }
        if (inkCount < 8) {
            return 0;
        }

        // 连通域过滤：文字笔画成串，照片噪点多半是孤立像素
        boolean[] visited = new boolean[total];
        int[] queue = new int[total];
        int minComponent = Math.max(4, inkCount / 200);
        int kept = 0;
        int residual = 0;
        for (int start = 0; start < total; start++) {
            if (!ink[start] || visited[start]) {
                continue;
            }
            int head = 0;
            int tail = 0;
            queue[tail++] = start;
            visited[start] = true;
            while (head < tail) {
                int p = queue[head++];
                int px = p % sw;
                int py = p / sw;
                if (px > 0) tail = push(p - 1, ink, visited, queue, tail);
                if (px + 1 < sw) tail = push(p + 1, ink, visited, queue, tail);
                if (py > 0) tail = push(p - sw, ink, visited, queue, tail);
                if (py + 1 < sh) tail = push(p + sw, ink, visited, queue, tail);
            }
            if (tail < minComponent) {
                continue;
            }
            for (int q = 0; q < tail; q++) {
                int p = queue[q];
                kept++;
                int contrast = brightInk ? afterGray[p] - bgAfter : bgAfter - afterGray[p];
                // 同一位置仍保持同向高对比，且灰度基本没变：这撮笔画没被擦掉
                if (contrast >= INK_RESIDUAL_CONTRAST && afterEdge[p] >= INK_RESIDUAL_EDGE
                        && Math.abs(afterGray[p] - beforeGray[p]) <= 24) {
                    residual++;
                }
            }
        }
        return kept == 0 ? 0 : residual / (double) kept;
    }

    /** 连通域 BFS：命中且未访问时入队并标记，返回新的队尾下标。 */
    private static int push(int index, boolean[] ink, boolean[] visited, int[] queue, int tail) {
        if (!ink[index] || visited[index]) {
            return tail;
        }
        visited[index] = true;
        queue[tail] = index;
        return tail + 1;
    }

    /** 采样点与上下左右邻点的最大灰度差（局部梯度）。 */
    private static int localEdge(BufferedImage image, int x, int y) {
        int g = gray(image.getRGB(x, y));
        int max = 0;
        if (x > 0) max = Math.max(max, Math.abs(g - gray(image.getRGB(x - 1, y))));
        if (x + 1 < image.getWidth()) max = Math.max(max, Math.abs(g - gray(image.getRGB(x + 1, y))));
        if (y > 0) max = Math.max(max, Math.abs(g - gray(image.getRGB(x, y - 1))));
        if (y + 1 < image.getHeight()) max = Math.max(max, Math.abs(g - gray(image.getRGB(x, y + 1))));
        return max;
    }

    /** 灰度数组的中位数（直方图法）。 */
    private static int medianGray(int[] values) {
        int[] histogram = new int[256];
        for (int value : values) {
            histogram[Math.max(0, Math.min(255, value))]++;
        }
        int half = values.length / 2;
        int seen = 0;
        for (int value = 0; value < 256; value++) {
            seen += histogram[value];
            if (seen > half) {
                return value;
            }
        }
        return 128;
    }

    /** 把 from 图中各框区域的内容贴到 to 图上（同尺寸坐标拷贝）。 */
    private static void paste(BufferedImage to, BufferedImage from, List<Rectangle> boxes) {
        Graphics2D g = to.createGraphics();
        try {
            for (Rectangle box : boxes) {
                Rectangle area = box.intersection(new Rectangle(0, 0,
                        from.getWidth(), from.getHeight()));
                if (area.isEmpty()) {
                    continue;
                }
                g.drawImage(from,
                        area.x, area.y, area.x + area.width, area.y + area.height,
                        area.x, area.y, area.x + area.width, area.y + area.height, null);
            }
        } finally {
            g.dispose();
        }
    }

    /** 框内灰度中位数（局部底色估计，步长采样）。 */
    private static int medianGray(BufferedImage image, Rectangle area) {
        List<Integer> values = new ArrayList<>();
        int step = Math.max(2, Math.min(area.width, area.height) / 32);
        for (int y = area.y; y < area.y + area.height; y += step) {
            for (int x = area.x; x < area.x + area.width; x += step) {
                values.add(gray(image.getRGB(x, y)));
            }
        }
        if (values.isEmpty()) {
            return 128;
        }
        values.sort(Integer::compareTo);
        return values.get(values.size() / 2);
    }

    private static int gray(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF)
                + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }
}
