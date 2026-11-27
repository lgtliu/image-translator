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
 *   <li>逐块计算「笔画残留率」（S5），超过阈值的块列为待优化；</li>
 *   <li>待优化块加大 mask 半径再修一次（只重跑这些块）；</li>
 *   <li><b>逐块择优</b>：取第一遍与二次中残留率更低的那一遍；</li>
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

    /** 二次修复时 mask 额外膨胀的像素数（方案 3.2：半径加 1）。 */
    private static final int RETRY_EXTRA_DILATION = 1;

    private final InpaintQualityAuditor auditor;
    private final LamaProperties properties;

    /** 擦除执行器接缝：生产环境绑定 {@link LamaInpaintService#inpaint}，单测可注入桩。 */
    @FunctionalInterface
    public interface Engine {
        BufferedImage erase(BufferedImage source, List<Rectangle> boxes, int extraDilation);
    }

    private final Engine engine;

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
        this((source, boxes, extraDilation) -> refineProperties.isEnabled()
                        ? refinedEraser.erase(source, boxes)
                        : lama.inpaint(source, boxes, extraDilation),
                auditor, properties);
    }

    InpaintGate(Engine engine, InpaintQualityAuditor auditor, LamaProperties properties) {
        this.engine = engine;
        this.auditor = auditor;
        this.properties = properties;
    }

    /**
     * 擦除全部文本框并执行门禁验收。
     *
     * @param source 原图
     * @param boxes  擦除框（原图坐标，已裁剪到图片边界）
     * @return 擦除报告：图片、逐块 skip 标记、告警与复核列表
     */
    public InpaintReport erase(BufferedImage source, List<Rectangle> boxes) {
        BufferedImage first = engine.erase(source, boxes, 0);

        // 第一遍逐块验收：只以「笔画残留率」为客观判据
        InpaintQualityAuditor.Report audit = auditor.audit(first, boxes,
                new Rectangle(0, 0, source.getWidth(), source.getHeight()));
        boolean[] skip = new boolean[boxes.size()];   // 新策略下恒为 false：译文必须绘制
        double[] firstRatio = new double[boxes.size()];
        List<Rectangle> failed = new ArrayList<>();
        List<Integer> failedIndex = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<Rectangle> needsReview = new ArrayList<>();
        for (int i = 0; i < boxes.size(); i++) {
            Rectangle box = boxes.get(i);
            double ratio = residualRatio(source, first, box);
            firstRatio[i] = ratio;
            boolean suspicious = audit.suspicious().contains(box);
            /*
             * 只按「笔画残留率」决定是否重擦：纹理可疑是审计口径的纹理判据，
             * 加大 mask 半径重擦不会让它变好，反而会让 3 框小批次的策略选择
             * 与 15 框整批不同（例如 VS 圆标首遍走 lama 擦净、二遍走 flat-ring
             * 只覆盖掩膜而把白字放回），因此可疑块只记告警，不重擦。
             */
            if (ratio > properties.getResidualThreshold()) {
                failed.add(box);
                failedIndex.add(i);
                log.info("擦除门禁：块 {} 首遍残留率 {}{}（二次优化）", i,
                        String.format("%.3f", ratio), suspicious ? "，纹理可疑" : "");
            } else if (suspicious) {
                log.info("擦除门禁：块 {} 首遍残留率 {}，纹理可疑但不重擦（仅提示复核）", i,
                        String.format("%.3f", ratio));
            }
        }

        BufferedImage result = first;
        int retryCount = 0;

        // 第二遍：只对失败块重跑，mask 半径 +1；避免整图重复推理
        if (!failed.isEmpty() && retryCount < Math.max(0, properties.getMaxRetry())) {
            try {
                BufferedImage second = engine.erase(source, failed, RETRY_EXTRA_DILATION);
                result = copyImage(first);
                paste(result, second, failed);
                retryCount++;
            } catch (Exception e) {
                log.warn("二次修复失败，沿用首遍结果：{}", e.getMessage());
            }
        }

        // 终判：逐块在「首遍」与「二次」之间择优，选残留率更低的；
        // 仍超阈值只提示复核，绝不回贴原图、绝不吞掉译文。
        for (int k = 0; k < failedIndex.size(); k++) {
            int i = failedIndex.get(k);
            Rectangle box = failed.get(k);
            double secondRatio = residualRatio(source, result, box);
            if (secondRatio > firstRatio[i]) {
                // 首遍更干净：把首遍该块贴回结果图
                paste(result, first, List.of(box));
                secondRatio = firstRatio[i];
            }
            if (secondRatio > properties.getResidualThreshold()) {
                needsReview.add(box);
                warnings.add("inpaint:needsReview@" + box.x + "," + box.y);
                log.warn("擦除门禁：块 {} 择优后残留率 {}，保留擦除结果并绘制译文（需复核）",
                        i, String.format("%.3f", secondRatio));
            }
        }

        return new InpaintReport(result, skip, warnings, retryCount, needsReview);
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

    private static BufferedImage copyImage(BufferedImage source) {
        BufferedImage copy = new BufferedImage(source.getWidth(), source.getHeight(),
                BufferedImage.TYPE_INT_RGB);
        Graphics2D g = copy.createGraphics();
        try {
            g.drawImage(source, 0, 0, null);
        } finally {
            g.dispose();
        }
        return copy;
    }
}
