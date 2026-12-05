package com.example.demo.service;

import com.example.demo.inpaint.InpaintGate;
import com.example.demo.model.DamageReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 成图损伤检测（2026-11-29）。
 *
 * <p>擦除与回写最怕「改完看不出来」和「改完毁图」两类问题，人工逐张放大会很慢。
 * 本服务在出图前对比原图与擦除底图，把可见损伤固化成结构化报告，随响应返回：</p>
 * <ol>
 *   <li><b>擦除残留</b>：用 {@link InpaintGate#inkResidualRatio} 找框内仍保留的笔画，
 *       连「一个字都没擦」的块也能识别；</li>
 *   <li><b>纹理抹平</b>：原框内有纹理、擦除后变成平坦色块，且周边确实有纹理；</li>
 *   <li><b>亮度断层</b>：擦除后的框内均值与周边环带差异过大，边界会看出色块；</li>
 *   <li><b>擦除越界</b>：文本框以外的像素被改动，说明掩膜/回贴破坏了非文字区域；</li>
 *   <li><b>分辨率变化</b>：成图尺寸与原图不一致。</li>
 * </ol>
 *
 * <p>报告只描述问题，不修改像素；真正的回退/重擦由 {@link InpaintGate} 在擦除阶段完成。</p>
 */
@Service
public class ImageDamageDetector {

    private static final Logger log = LoggerFactory.getLogger(ImageDamageDetector.class);

    /** 擦除残留的最低报告阈值。 */
    private static final double RESIDUAL_MIN = 0.25;

    /** 纹理抹平 / 亮度断层的最低报告阈值。 */
    private static final double PATCH_MIN = 0.35;

    /** 达到该严重度即判定「图片有损伤」，需要在响应里提示复核。 */
    private static final double DAMAGE_THRESHOLD = 0.30;

    /** 周边环带宽度（像素）。 */
    private static final int RING = 6;

    /** 越界检查时忽略框外这一圈：掩膜本身会外扩，属于正常擦除范围。 */
    private static final int OUTSIDE_MARGIN = 24;

    /**
     * 对比原图与擦除底图，产出损伤报告。
     *
     * @param original 原图
     * @param cleaned  擦除后、尚未绘制译文的底图
     * @param boxes    实际擦除框（原图坐标）
     * @param bounds   图片边界
     * @return 损伤报告（无问题时 {@code damaged=false}）
     */
    public DamageReport audit(BufferedImage original, BufferedImage cleaned,
                              List<Rectangle> boxes, Rectangle bounds) {
        return audit(original, cleaned, boxes, bounds, null);
    }

    /**
     * 带擦除掩膜的损伤报告：{@code eraseMask}（w×h，1=擦除器计划内改动）非空时，
     * 掩膜内的改动视为正常擦除而非越界。
     *
     * <p>此前 outside 判据按「文本框 ±24px」容忍掩膜外扩，但饱和小框外扩 35px、
     * 胶囊描边框外扩更大，计划内的擦除被误报为越界损伤（主图-4 实测 0.110%
     * 假阳性触发 needsReview）。掩膜是擦除器的权威改动记录，比任何几何放宽都准。</p>
     */
    public DamageReport audit(BufferedImage original, BufferedImage cleaned,
                              List<Rectangle> boxes, Rectangle bounds, byte[] eraseMask) {
        List<DamageReport.Issue> issues = new ArrayList<>();
        if (original.getWidth() != cleaned.getWidth() || original.getHeight() != cleaned.getHeight()) {
            issues.add(new DamageReport.Issue("resolution", "分辨率变化",
                    0, 0, cleaned.getWidth(), cleaned.getHeight(), 1.0,
                    "成图尺寸 " + cleaned.getWidth() + "×" + cleaned.getHeight()
                            + " 与原图 " + original.getWidth() + "×" + original.getHeight() + " 不一致"));
            return new DamageReport(true, 0, 1.0, issues);
        }

        int checked = 0;
        for (Rectangle raw : boxes) {
            Rectangle box = raw.intersection(bounds);
            if (box.width < 8 || box.height < 8) {
                continue;
            }
            checked++;
            auditBox(original, cleaned, box, issues);
        }

        double outside = outsideChangeRatio(original, cleaned, boxes, bounds, eraseMask);
        if (outside > 0) {
            issues.add(new DamageReport.Issue("outside", "擦除越界",
                    0, 0, bounds.width, bounds.height, Math.min(1.0, outside * 300),
                    "文本框以外有 " + String.format("%.3f", outside * 100)
                            + "% 的像素被改动，可能破坏商品/背景结构"));
        }

        double score = issues.stream().mapToDouble(DamageReport.Issue::severity).max().orElse(0);
        boolean damaged = score >= DAMAGE_THRESHOLD;
        if (issues.isEmpty()) {
            log.info("损伤检测通过：检查 {} 个擦除区域，未见可见损伤", checked);
        } else {
            log.warn("损伤检测：检查 {} 个擦除区域，{} 项可疑，最高严重度 {}",
                    checked, issues.size(), String.format("%.2f", score));
            for (DamageReport.Issue issue : issues) {
                log.warn("损伤项 [{}] {} ({},{},{}×{}) {}",
                        issue.type(), issue.label(), issue.x(), issue.y(),
                        issue.width(), issue.height(), issue.detail());
            }
        }
        return new DamageReport(damaged, checked, score, issues);
    }

    /** 单框检查：残留笔画、纹理抹平、亮度断层。 */
    private void auditBox(BufferedImage original, BufferedImage cleaned, Rectangle box,
                          List<DamageReport.Issue> issues) {
        double residual = InpaintGate.inkResidualRatio(original, cleaned, box);
        if (residual >= RESIDUAL_MIN) {
            issues.add(new DamageReport.Issue("residual", "擦除残留",
                    box.x, box.y, box.width, box.height, residual,
                    "框内仍有 " + Math.round(residual * 100) + "% 的原文笔画残留"));
        }

        int inset = Math.max(2, Math.min(box.width, box.height) / 8);
        Rectangle inner = new Rectangle(box.x + inset, box.y + inset,
                box.width - inset * 2, box.height - inset * 2)
                .intersection(new Rectangle(0, 0, original.getWidth(), original.getHeight()));
        if (inner.width < 4 || inner.height < 4) {
            return;
        }
        double[] before = grayStats(original, inner);
        double[] after = grayStats(cleaned, inner);
        double beforeBgStd = backgroundStd(original, inner);
        double[] ring = ringStats(cleaned, box,
                new Rectangle(0, 0, cleaned.getWidth(), cleaned.getHeight()));
        if (ring == null) {
            return;
        }
        /*
         * 纹理抹平只在「框内本来就有背景纹理」时成立：
         * 用「中位灰度 ±24 的背景像素」估计原图纹理，避免把文字本身的高方差
         * 当成纹理（纯色面板上的白字擦完本来就该是平的）。
         * 再要求周边确实有纹理，防止把正常的面板/色条判成补丁。
         */
        if (beforeBgStd >= 12 && after[1] < Math.max(3.5, beforeBgStd * 0.32) && ring[1] >= 12) {
            double severity = 1 - after[1] / Math.max(1e-6, beforeBgStd);
            if (severity >= PATCH_MIN) {
                issues.add(new DamageReport.Issue("patch", "纹理抹平",
                        box.x, box.y, box.width, box.height, severity,
                        "框内纹理被抹成平涂（标准差 " + String.format("%.1f", after[1])
                                + "，原图背景 " + String.format("%.1f", beforeBgStd)
                                + "，周边 " + String.format("%.1f", ring[1]) + "）"));
            }
        }
        double shift = Math.abs(after[0] - ring[0]);
        double shiftBefore = Math.abs(before[0] - ring[0]);
        if (shift >= 16 && shiftBefore < 10) {
            double severity = Math.min(1.0, shift / 40.0);
            if (severity >= PATCH_MIN) {
                issues.add(new DamageReport.Issue("color", "亮度断层",
                        box.x, box.y, box.width, box.height, severity,
                        "擦除区与周边亮度差 " + Math.round(shift) + " 级，边界会看出色块"));
            }
        }
    }

    /**
     * 擦除是否改动了文本框以外的像素。
     *
     * <p>允许区 = 文本框 ±{@link #OUTSIDE_MARGIN}（掩膜外扩的兜底容忍）
     * ∪ {@code eraseMask} 非零区（擦除器声明的计划重绘区，含饱和小框与
     * 胶囊描边框的外扩）。允许区之外的改动才是回贴/颗粒注入越界。</p>
     *
     * @param eraseMask 擦除器实际重绘掩膜（w×h），null 时退回纯几何容忍
     * @return 被改动的越界像素占「框外采样点」的比例；低于报告门槛时返回 0
     */
    private double outsideChangeRatio(BufferedImage original, BufferedImage cleaned,
                                      List<Rectangle> boxes, Rectangle bounds, byte[] eraseMask) {
        List<Rectangle> padded = new ArrayList<>(boxes.size());
        for (Rectangle box : boxes) {
            Rectangle area = box.intersection(bounds);
            padded.add(new Rectangle(area.x - OUTSIDE_MARGIN, area.y - OUTSIDE_MARGIN,
                    area.width + OUTSIDE_MARGIN * 2, area.height + OUTSIDE_MARGIN * 2)
                    .intersection(bounds));
        }
        int step = 2;
        long changed = 0;
        long samples = 0;
        for (int y = 0; y < bounds.height; y += step) {
            for (int x = 0; x < bounds.width; x += step) {
                if (insideAny(padded, x, y)) {
                    continue;
                }
                if (eraseMask != null && eraseMask.length == bounds.width * bounds.height
                        && eraseMask[y * bounds.width + x] != 0) {
                    continue;
                }
                samples++;
                if (pixelChanged(original.getRGB(x, y), cleaned.getRGB(x, y))) {
                    changed++;
                }
            }
        }
        if (samples < 200 || changed < 60) {
            return 0;
        }
        double ratio = changed / (double) samples;
        return ratio >= 0.0004 ? ratio : 0;
    }

    private boolean insideAny(List<Rectangle> boxes, int x, int y) {
        for (Rectangle box : boxes) {
            if (box.contains(x, y)) {
                return true;
            }
        }
        return false;
    }

    /** 任一通道差超过 18 视为像素被改动（低于肉眼可辨的噪声不参与）。 */
    private boolean pixelChanged(int a, int b) {
        int dr = Math.abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF));
        int dg = Math.abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF));
        int db = Math.abs((a & 0xFF) - (b & 0xFF));
        return Math.max(dr, Math.max(dg, db)) >= 18;
    }

    /** 矩形内灰度均值与标准差（步长采样）。 */
    private double[] grayStats(BufferedImage image, Rectangle area) {
        int step = Math.max(1, Math.min(area.width, area.height) / 48);
        long sum = 0;
        long sumSq = 0;
        int count = 0;
        for (int y = area.y; y < area.y + area.height; y += step) {
            for (int x = area.x; x < area.x + area.width; x += step) {
                int gray = gray(image.getRGB(x, y));
                sum += gray;
                sumSq += (long) gray * gray;
                count++;
            }
        }
        if (count == 0) {
            return new double[]{0, 0};
        }
        double mean = (double) sum / count;
        return new double[]{mean, Math.sqrt(Math.max(0, (double) sumSq / count - mean * mean))};
    }

    /**
     * 原图框内的「背景纹理」强度：灰度中位绝对偏差 MAD × 1.4826。
     *
     * <p>文字笔画只占少数时不会抬高中位数附近的离散度；双峰纹理（棋盘格、
     * 木纹）即便两侧各占一半，MAD 仍然很大。比普通标准差更不容易被字形本身带偏。</p>
     */
    private double backgroundStd(BufferedImage image, Rectangle area) {
        int step = Math.max(1, Math.min(area.width, area.height) / 48);
        int[] values = new int[(area.width / step + 1) * (area.height / step + 1)];
        int count = 0;
        for (int y = area.y; y < area.y + area.height; y += step) {
            for (int x = area.x; x < area.x + area.width; x += step) {
                values[count++] = gray(image.getRGB(x, y));
            }
        }
        if (count == 0) {
            return 0;
        }
        int[] sorted = java.util.Arrays.copyOf(values, count);
        java.util.Arrays.sort(sorted);
        int median = sorted[count / 2];
        int[] deviations = new int[count];
        for (int i = 0; i < count; i++) {
            deviations[i] = Math.abs(values[i] - median);
        }
        java.util.Arrays.sort(deviations);
        return 1.4826 * deviations[count / 2];
    }

    /** 框外一圈环带的灰度均值与标准差；无样本时返回 null。 */
    private double[] ringStats(BufferedImage image, Rectangle box, Rectangle bounds) {
        Rectangle outer = new Rectangle(box.x - RING, box.y - RING,
                box.width + RING * 2, box.height + RING * 2).intersection(bounds);
        long sum = 0;
        long sumSq = 0;
        int count = 0;
        for (int y = outer.y; y < outer.y + outer.height; y += 2) {
            for (int x = outer.x; x < outer.x + outer.width; x += 2) {
                if (box.contains(x, y)) {
                    continue;
                }
                int gray = gray(image.getRGB(x, y));
                sum += gray;
                sumSq += (long) gray * gray;
                count++;
            }
        }
        if (count == 0) {
            return null;
        }
        double mean = (double) sum / count;
        return new double[]{mean, Math.sqrt(Math.max(0, (double) sumSq / count - mean * mean))};
    }

    private int gray(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }
}
