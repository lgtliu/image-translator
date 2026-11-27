package com.example.demo.inpaint;

import com.example.demo.config.RefineProperties;
import com.example.demo.service.LamaInpaintService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * 无损擦除器（v9）：用三条互补路径替换原来「整图缩放到 1024 → LaMa → 双线性放大」的做法。
 *
 * <h2>为什么原方案会留下痕迹</h2>
 * <ol>
 *   <li><b>缩放损失</b>：1254 的图被压到 1024 再放大回来，擦除区永远比周边糊一层；</li>
 *   <li><b>矩形掩膜</b>：整框涂黑让模型「重绘」一大块，木纹、渐变、布光会被脑补成平色补丁；</li>
 *   <li><b>无色调对齐</b>：模型输出的整体亮度/色温与周边有偏差，形成看得出轮廓的「淡字影」。</li>
 * </ol>
 *
 * <h2>三条路径</h2>
 * <ul>
 *   <li><b>A 纯色块 dominantFlat</b>：小字号 + 环带颜色极纯（徽章、胶囊、马克杯），
 *       直接用环带主色簇的平面拟合填充。零纹理差异，比模型更完美，也不消耗算力。</li>
 *   <li><b>B 光滑背景 harmonic</b>：环带方差极低（墙面、渐变底），在窗口内解 Laplace 方程，
 *       边界固定为真实像素。结果只有大尺度明暗，<b>不可能复现任何字形结构</b>，
 *       这是消灭「淡字影」的根本手段。</li>
 *   <li><b>C 纹理背景 lama</b>：复杂背景按 512 原生 1:1 滑窗推理（stride 384 + 高斯权重融合），
 *       再在<b>模型原始输出</b>上做环带色差平面拟合（鲁棒 MAD 剔除离群），
 *       把非线性残差扩散 0.5 倍补进孔内。</li>
 * </ul>
 *
 * <p>三条路径结束后统一做颗粒匹配：从环带估高频噪声强度并注入擦除区，
 * 使 100% 放大下噪声质地也一致。</p>
 */
@Service
public class RefinedEraser {

    private static final Logger log = LoggerFactory.getLogger(RefinedEraser.class);

    private final LamaInpaintService lama;
    private final RefineProperties props;

    public RefinedEraser(LamaInpaintService lama, RefineProperties props) {
        this.lama = lama;
        this.props = props;
    }

    /** 擦除全部文本框，返回与入参同尺寸的新图（原图对象不被修改） */
    public BufferedImage erase(BufferedImage source, List<Rectangle> boxes) {
        int w = source.getWidth();
        int h = source.getHeight();
        float[][][] px = toFloat(source);
        float[][][] cur = copy(px);
        byte[] all = new byte[w * h];
        byte[] textured = new byte[w * h];   // 只有走模型重建的区域才值得补颗粒感
        List<String> methods = new ArrayList<>();

        Rectangle imageBounds = new Rectangle(0, 0, w, h);
        for (Rectangle raw : boxes) {
            Rectangle box = raw.intersection(imageBounds);
            if (box.width < 4 || box.height < 4) continue;
            byte[] base = strokeMask(px, w, h, box, 4);
            /*
             * 白字压在实心图形上（VS 圆标、深色徽章）时，环带取样会把框外的白卡片算进来，
             * 判据整体反过来：图形被当笔画、字被当背景，擦完只剩一块淡紫疙瘩。
             * 用「框内边框色更接近哪一侧」做翻转检测，反相时重新取字；
             * 这类框一律交给 LaMa 重建图形本身（纯色填充会把圆标的边角当底色）。
             */
            boolean inverted = invertedMask(base, px, w, h, box);
            if (inverted) base = invertInBox(base, w, h, box);
            byte[] mask = dilate(dilate(dilate(base, w, h, 9), w, h, 5), w, h, props.getMaskGrow() * 2 + 1);
            if (count(mask) == 0) continue;

            // 纯色块路径再多放 3px：白字在深色胶囊/徽章上通常带一圈辉光，按字形掩膜收不干净
            byte[] wide = dilate(mask, w, h, 15);
            // 矮行文字（标题条、胶囊、徽章）：掩膜不许出框太多，否则会越过色块边界把底色涂错
            if (box.height <= 60) {
                clipToBox(mask, w, h, box, 7);
                clipToBox(wide, w, h, box, 10);
            }

            long boxArea = (long) box.width * box.height;
            String method;
            if (!inverted && box.height <= props.getFlatMaxHeight() && boxArea <= props.getMaxFlatArea()
                    && flatFill(cur, px, wide, w, h, box)) {
                mask = wide;
                method = "flat";
            } else if (!inverted && boxArea <= props.getMaxFlatArea()
                    && (box.height <= 60
                        /*
                         * 62–120px 的标签行（THEM/YOU 这类压在实心色条上的白字）也算矮行：
                         * 只要环带足够平（std<4.5）且是中性/深色（亮度<190），平面填充比
                         * harmonic+lama 更干净。亮色（黄胶囊）不在此列——放宽到 90px 曾让
                         * 详情-4 的胶囊右半段出现偏亮矩形，所以这里用「环带平坦度 + 亮度」双闸。
                         */
                        || (box.height <= 120 && ringStd(px, mask, w, h) < 4.5
                            && ringLum(px, mask, w, h) < 190))
                    && planeFillFromRing(cur, px, wide, w, h, box)) {
                // 环带颜色极纯（徽章/胶囊/色带）但主色簇判据没过（图标、渐变干扰）时，
                // 直接拿环带做平面拟合填充：比让模型去「脑补」一块纯色更干净。
                // 90px 以内都适用：62–72px 的标题条正是「填充色比条亮一截」的重灾区
                mask = wide;
                method = "flat-ring";
            } else if (ringStd(px, mask, w, h) < props.getSmoothRingStd()) {
                /*
                 * 盒子横跨「平坦墙 + 头发/人物」时，整体调和会把头发一起涂平。
                 * 因此两条路径都跑：先 LaMa 重建（纹理区域正确），再用调和结果覆盖，
                 * 但只覆盖「局部非掩膜邻域方差低」的像素 —— 头发这类高方差区保留 LaMa。
                 * 环带已经极平整（< 8）时不必跑 LaMa，纯调和更干净也更省时。
                 */
                double ring = ringStd(px, mask, w, h);
                /*
                 * 环带标准差小不代表「背景里没有结构」：标题横跨头发、窗纱折痕时，
                 * 环带统计上依然很平，但掩膜旁边就是高方差像素。纯调和会把那缕头发涂成一团雾，
                 * 所以再查一遍掩膜外侧的局部方差，粗糙像素占比高就不许走纯调和。
                 */
                if (!inverted && ring < 8.0 && boxArea <= props.getMaxFlatArea() && boundaryRoughness(px, mask, w, h) < 0.15
                        && harmonicFill(px, cur, mask, w, h, box)) {
                    method = "harmonic";
                    methods.add(method);
                    or(all, mask);
                    continue;
                }
                lamaFill(cur, mask, w, h, box);
                float[][][] lamaCopy = copy(cur);
                /*
                 * 大块标题 + 平坦散景底：环带会把远处亮部当成本地底色，调和会把整块抹成一片白雾，
                 * 这种只保留 LaMa + harmonize。反过来，大块标题压在发丝/窗纱上（边界粗糙度高）时
                 * 仍然要跑软融合，否则头发会被模型补齐成一块亮斑。
                 */
                boolean bigFlatBox = boxArea > props.getMaxFlatArea() && boundaryRoughness(px, mask, w, h) < 0.25;
                if (!inverted && !bigFlatBox && harmonicFill(px, cur, mask, w, h, box)) {
                    boolean[] smooth = smoothMap(px, mask, w, h, 12, 12.0);
                    // 软融合：平滑度图羽化后加权，避免「调和/LaMa」硬切换出现色块接缝
                    float[] alpha = feather(smoothMask(smooth), w, h, 5.0);
                    for (int i = 0; i < w * h; i++) {
                        if (mask[i] == 0) continue;
                        float a = Math.min(1f, Math.max(0f, alpha[i] * 2f - 0.5f));
                        int y = i / w, x = i % w;
                        for (int c = 0; c < 3; c++)
                            cur[y][x][c] = cur[y][x][c] * a + lamaCopy[y][x][c] * (1 - a);
                    }
                    method = "harmonic+lama";
                } else {
                    method = "lama";
                }
            } else {
                lamaFill(cur, mask, w, h, box);
                method = "lama";
            }
            if (method.contains("lama")) or(textured, mask);
            /*
             * 小图形（标题条/胶囊/徽章）擦完常比环带亮一截：白字外圈的辉光把填充色拉亮了。
             * 这里把「填充区内部的中位色」拉到「环带中位色」，只对矮框生效，
             * 照片类大框继续交给 harmonize，避免把人脸/头发整体压暗。
             */
            if (box.height <= 120 && !method.equals("lama") && !method.equals("flat-ring"))
                matchRingColor(px, cur, mask, w, h, box);
            // 大块雾（LaMa 在亮散景上重建的整片偏色）：低频局部场校正
            if ((long) box.width * box.height >= 15000 && method.contains("lama"))
                fogBalance(px, cur, mask, w, h, box);
            if (props.isVerbose()) log.info("[box] {} -> {}", box, method);
            methods.add(method);
            or(all, mask);
            if (props.isVerbose()) {
                log.debug("擦除 {} → {} ({})", box, method, methodLabel(method));
            }
        }

        if (props.isGrain()) grain(px, cur, textured, w, h);
        for (int i = 0; i < w * h; i++) {
            if (all[i] == 0) {
                int y = i / w;
                int x = i % w;
                cur[y][x][0] = px[y][x][0];
                cur[y][x][1] = px[y][x][1];
                cur[y][x][2] = px[y][x][2];
            }
        }
        log.info("无损擦除完成：{} 个区域，策略 {}，尺寸 {}×{}", boxes.size(), methods, w, h);
        return toImage(cur, w, h);
    }

    private String methodLabel(String m) {
        return switch (m) {
            case "flat" -> "纯色块平面填充";
            case "harmonic" -> "光滑背景调和填充";
            case "bicolor" -> "双色块最近邻延伸";
            case "bar" -> "实色条内刷色";
            default -> "LaMa 原生窗口重建";
        };
    }

    // ==================================================== A. 纯色块

    /** 环带主色簇足够纯时，用平面拟合填满掩膜，返回是否采用 */
    private boolean flatFill(float[][][] cur, float[][][] src, byte[] mask, int w, int h, Rectangle box) {
        int pad = 32;
        int x0 = Math.max(0, box.x - pad), y0 = Math.max(0, box.y - pad);
        int x1 = Math.min(w, box.x + box.width + pad), y1 = Math.min(h, box.y + box.height + pad);

        List<float[]> cols = new ArrayList<>();
        List<float[]> coords = new ArrayList<>();
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                if (mask[y * w + x] != 0) continue;
                cols.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
                coords.add(new float[]{x, y});
            }
        if (cols.size() < 60) return false;

        float[] med = median(cols);
        List<float[]> keep = new ArrayList<>();
        List<float[]> keepXY = new ArrayList<>();
        for (int i = 0; i < cols.size(); i++) {
            float[] c = cols.get(i);
            if (Math.sqrt(sq(c[0] - med[0], c[1] - med[1], c[2] - med[2])) < 22) {
                keep.add(c);
                keepXY.add(coords.get(i));
            }
        }
        if (keep.size() < cols.size() * 0.5) return false;

        double std = 0;
        for (int c = 0; c < 3; c++) {
            double mean = 0;
            for (float[] v : keep) mean += v[c];
            mean /= keep.size();
            double ss = 0;
            for (float[] v : keep) ss += (v[c] - mean) * (v[c] - mean);
            std += Math.sqrt(ss / keep.size());
        }
        if (std / 3 > 8.0) return false;

        // 只给「有明确颜色」的色块做平面填充；近中性的白/灰底（窗纱、沙发、桌面、白卡纸）
        // 自带有明暗渐变，平填会留下一块死白/死灰的矩形板——这类一律交给调和或 LaMa。
        float mx = 0, mn = 0;
        for (int c = 0; c < 3; c++) {
            double mean = 0;
            for (float[] v : keep) mean += v[c];
            mean /= keep.size();
            mx = Math.max(mx, (float) mean);
            mn = Math.min(mn, (float) mean);
        }
        if (mx - mn < 22) return false;

        float[] xs = new float[keep.size()], ys = new float[keep.size()];
        float[][] vals = new float[keep.size()][];
        for (int i = 0; i < keep.size(); i++) {
            xs[i] = keepXY.get(i)[0];
            ys[i] = keepXY.get(i)[1];
            vals[i] = keep.get(i);
        }
        double[] coef = planeFit(xs, ys, vals);
        float[] alpha = feather(mask, w, h, 1.2);
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                float a = alpha[y * w + x];
                if (a <= 0) continue;
                float[] plane = planeEval(coef, x, y);
                for (int c = 0; c < 3; c++)
                    cur[y][x][c] = cur[y][x][c] * (1 - a) + plane[c] * a;
            }
        return true;
    }

        /**
     * 环带平面填充：只在框外真实像素上做鲁棒平面拟合，然后整块填进掩膜。
     * 适用于「背景是一整块纯色/轻微渐变」的小字块（徽章、胶囊、色带）——
     * 主色簇判据（flatFill）被图标白光或渐变干扰时，这条兜底比让模型去脑补更干净。
     */
    private boolean planeFillFromRing(float[][][] cur, float[][][] src, byte[] mask, int w, int h, Rectangle box) {
        // 主取样：贴着掩膜外 0~12px 的环带（局部色最可信，能跟着背景渐变走，不会把远处暖光抹平）
        int ringPad = 18;
        byte[] nearMask = dilate(mask, w, h, 25);   // r=12
        List<float[]> cols = new ArrayList<>();
        List<float[]> xys = new ArrayList<>();
        int rx0 = Math.max(0, box.x - ringPad), ry0 = Math.max(0, box.y - ringPad);
        int rx1 = Math.min(w, box.x + box.width + ringPad), ry1 = Math.min(h, box.y + box.height + ringPad);
        for (int y = ry0; y < ry1; y++)
            for (int x = rx0; x < rx1; x++) {
                int i = y * w + x;
                if (mask[i] != 0 || nearMask[i] == 0) continue;
                cols.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
                xys.add(new float[]{x, y});
            }

        // 次取样：上/下/左/右四条正交带（离框 5~32px）——环带太窄时补充样本
        if (cols.size() < 80) {
            int near = 5, far = 32;
            for (int y = box.y + near; y < box.y + box.height - near; y++) {
                addBand(cols, xys, src, mask, w, h, box.x - far, box.x - near, y, y + 1, box);
                addBand(cols, xys, src, mask, w, h, box.x + box.width + near, box.x + box.width + far, y, y + 1, box);
            }
            for (int x = box.x + near; x < box.x + box.width - near; x++) {
                addBand(cols, xys, src, mask, w, h, x, x + 1, box.y - far, box.y - near, box);
                addBand(cols, xys, src, mask, w, h, x, x + 1, box.y + box.height + near, box.y + box.height + far, box);
            }
        } else {
            // 近环带够用；仍补一小撮外侧样本让平面拟合有梯度依据
            int near = 5, far = 40;
            for (int y = box.y + near; y < box.y + box.height - near; y += 3) {
                addBand(cols, xys, src, mask, w, h, box.x - far, box.x - 25, y, y + 1, box);
                addBand(cols, xys, src, mask, w, h, box.x + box.width + 25, box.x + box.width + far, y, y + 1, box);
            }
        }
        if (cols.size() < 80) return false;
        // 环带里常混进卡片图标的白、块外背景，用全体中位会被拉成「中间色」→ 两条判据同时失效。
        // 改成先取最密的同色簇（RGB 5bit 量化桶），再只用这一簇做平面拟合。
        int[] hist = new int[32768];
        for (float[] c : cols) {
            int r = Math.min(31, (int) (c[0] / 8)), g = Math.min(31, (int) (c[1] / 8)), b = Math.min(31, (int) (c[2] / 8));
            hist[(r << 10) | (g << 5) | b]++;
        }
        int bestKey = 0, bestCnt = 0;
        for (int k = 0; k < hist.length; k++) if (hist[k] > bestCnt) { bestCnt = hist[k]; bestKey = k; }
        float[] seed = {(bestKey >> 10) * 8f + 4, ((bestKey >> 5) & 31) * 8f + 4, (bestKey & 31) * 8f + 4};
        List<float[]> kv = new ArrayList<>(), kxy = new ArrayList<>();
        for (int i = 0; i < cols.size(); i++) {
            float[] c = cols.get(i);
            if (Math.sqrt(sq(c[0] - seed[0], c[1] - seed[1], c[2] - seed[2])) < 30) {
                kv.add(c);
                kxy.add(xys.get(i));
            }
        }
        if (kv.size() < 60 || kv.size() < cols.size() * 0.3) {
            if (props.isVerbose()) log.info("[plane] {} 同色簇太小 {}/{}，放弃", box, kv.size(), cols.size());
            return false;
        }

        double std = 0;
        for (int c = 0; c < 3; c++) {
            double mean = 0;
            for (float[] v : kv) mean += v[c];
            mean /= kv.size();
            double ss = 0;
            for (float[] v : kv) ss += (v[c] - mean) * (v[c] - mean);
            std += Math.sqrt(ss / kv.size());
        }
        if (std / 3 > 14.0) {
            if (props.isVerbose()) log.info("[plane] {} 簇内 std={} 太散，放弃", box, String.format("%.1f", std / 3));
            return false;
        }

        // 中性白/浅灰底不能走平面填充：窗纱折痕、墙面光斑这些结构会被抹成一整块色板。
        // 只让「有明确颜色」的色块（徽章紫、胶囊紫、贴纸黄）走这条路；
        // 例外是中灰/深灰的标题条（THEM 那种灰条 sat≈0，但亮度明显低于白卡片）——
        // 这类框用调和/LaMa 补出来总会亮一截，只有取环带本色才干净。
        float[] mean = new float[3];
        for (float[] v : kv) {
            mean[0] += v[0];
            mean[1] += v[1];
            mean[2] += v[2];
        }
        mean[0] /= kv.size();
        mean[1] /= kv.size();
        mean[2] /= kv.size();
        float mx = Math.max(mean[0], Math.max(mean[1], mean[2]));
        float mn = Math.min(mean[0], Math.min(mean[1], mean[2]));
        float lum = (mean[0] + mean[1] + mean[2]) / 3f;
        if (mx - mn < 22 && lum > 200) {
            if (props.isVerbose()) log.info("[plane] {} 底色近中性且偏亮（sat={} lum={}），交回调和/LaMa",
                    box, String.format("%.0f", mx - mn), String.format("%.0f", lum));
            return false;
        }

        float[] xs = new float[kv.size()], ys = new float[kv.size()];
        float[][] vals = new float[kv.size()][];
        for (int i = 0; i < kv.size(); i++) {
            xs[i] = kxy.get(i)[0];
            ys[i] = kxy.get(i)[1];
            vals[i] = kv.get(i);
        }
        double[] coef = planeFit(xs, ys, vals);
        float[] alpha = feather(mask, w, h, 1.2);
        for (int y = Math.max(0, box.y - 4); y < Math.min(h, box.y + box.height + 4); y++)
            for (int x = Math.max(0, box.x - 4); x < Math.min(w, box.x + box.width + 4); x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                float a = Math.min(1f, alpha[i]);
                float[] plane = planeEval(coef, x, y);
                for (int c = 0; c < 3; c++)
                    cur[y][x][c] = cur[y][x][c] * (1 - a) + plane[c] * a;
            }
        return true;
    }

    /** 采集矩形带内、不在掩膜里的像素（越界安全） */
    private void addBand(List<float[]> cols, List<float[]> xys, float[][][] src, byte[] mask,
                         int w, int h, int x0, int x1, int y0, int y1, Rectangle box) {
        for (int y = Math.max(0, y0); y < Math.min(h, y1); y++)
            for (int x = Math.max(0, x0); x < Math.min(w, x1); x++) {
                if (mask[y * w + x] != 0) continue;
                cols.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
                xys.add(new float[]{x, y});
            }
    }

    /** 掩膜外侧 3~9px 环带里「粗糙（局部方差高）」像素占比：0 是纯平坦，1 是全是纹理 */
    private double boundaryRoughness(float[][][] src, byte[] mask, int w, int h) {
        boolean[] smooth = smoothMap(src, mask, w, h, 14, 8.0);
        byte[] outer = dilate(mask, w, h, 19);   // r=9
        long band = 0, rough = 0;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                if (mask[i] != 0 || outer[i] == 0) continue;
                band++;
                if (!smooth[i]) rough++;
            }
        return band == 0 ? 0 : (double) rough / band;
    }

    /** 把掩膜裁到「文本框各方向外扩 pad 像素」以内，避免填充越出色块边界 */
    private void clipToBox(byte[] mask, int w, int h, Rectangle box, int pad) {
        int x0 = Math.max(0, box.x - pad), y0 = Math.max(0, box.y - pad);
        int x1 = Math.min(w, box.x + box.width + pad), y1 = Math.min(h, box.y + box.height + pad);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                if (x >= x0 && x < x1 && y >= y0 && y < y1) continue;
                mask[y * w + x] = 0;
            }
    }

    // ==================================================== B. 光滑背景

    /** 判断像素是否落在掩膜内部（半径 r 内全是掩膜像素）。
     *
     * <p>nearMask 的采样包含 (0,0) 自身，对「掩膜像素」恒真，不能用来判内部。</p>
     */
    private boolean deepInside(byte[] mask, int w, int h, int x, int y, int r) {
        for (int dy = -r; dy <= r; dy++)
            for (int dx = -r; dx <= r; dx++) {
                if (dx == 0 && dy == 0) continue;
                int nx = x + dx, ny = y + dy;
                if (nx < 0 || ny < 0 || nx >= w || ny >= h) return false;
                if (mask[ny * w + nx] == 0) return false;
            }
        return true;
    }

    /**
     * 把填充区的整体色偏拉回环带主色（只改亮度/色相的低频部分，不动纹理）。
     *
     * <p>用于「白字压在灰条/紫条/徽章上」这种框：填充色被笔画外圈的白色辉光带亮，
     * 边界没有硬接缝，但整块比周边亮一截，回填译文后就像块补丁。</p>
     */
    private void matchRingColor(float[][][] src, float[][][] cur, byte[] mask, int w, int h, Rectangle box) {
        // 两遍：第一遍把整块色偏拉回环带，第二遍按新的内部中位色再修一次残差
        for (int pass = 0; pass < 2; pass++) {
            if (!matchRingColorOnce(src, cur, mask, w, h, box)) return;
        }
    }

    private boolean matchRingColorOnce(float[][][] src, float[][][] cur, byte[] mask, int w, int h, Rectangle box) {
        int x0 = Math.max(0, box.x - 20), y0 = Math.max(0, box.y - 20);
        int x1 = Math.min(w, box.x + box.width + 20), y1 = Math.min(h, box.y + box.height + 20);
        List<float[]> ring = new ArrayList<>();
        List<float[]> rxy = new ArrayList<>();
        List<float[]> inner = new ArrayList<>();
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                int i = y * w + x;
                if (mask[i] == 0) {
                    // 环带按「框内没被掩膜覆盖的像素」采样：按掩膜外 8–16px 取会在胖掩膜时跑到框外
                    ring.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
                    rxy.add(new float[]{x, y});
                } else if (deepInside(mask, w, h, x, y, 4)) {
                    inner.add(new float[]{cur[y][x][0], cur[y][x][1], cur[y][x][2]});
                }
            }
        if (ring.size() < 80 || inner.size() < 40) return false;
        float[] rm = median(ring);
        float[] im = median(inner);
        float[] shift = new float[3];
        double mag = 0;
        for (int c = 0; c < 3; c++) {
            shift[c] = Math.max(-60f, Math.min(60f, rm[c] - im[c]));
            mag += Math.abs(shift[c]);
        }
        if (mag < 9) return false;   // 本来就对上了，不必动
        float[] w8 = feather(mask, w, h, 3.0);
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                float a = Math.min(1f, w8[i] * 1.6f);
                for (int c = 0; c < 3; c++) cur[y][x][c] = clamp(cur[y][x][c] + shift[c] * a);
            }
        return true;
    }

    /**
     * 大块雾的低频校正（仅 LaMa 类大框）：模型在亮散景上重建出的雾块可能整体偏亮/偏冷，
     * 且框横跨渐变背景（白窗→暖沙发）时左右两端差 15–20 级，单一平移对不齐。
     *
     * <p>目标场用归一化卷积（见下），shift = 场 − 内部中位色，逐像素 clamp 后
     * feather 加权写入。场本身已平滑（sigma=25），笔画与周围缝隙获得几乎相同的
     * 校正量，不会打出条纹；中心偏移 < 10 级的框不动。</p>
     */
    private void fogBalance(float[][][] src, float[][][] cur, byte[] mask, int w, int h, Rectangle box) {
        /*
         * 采样范围自适应：胖掩膜（笔画 + 三轮膨胀 ≈ 29px）经常把 box±20 整个吞掉，
         * 环带采不够就直接放弃等于放弃校正——逐级外扩到 60 / 100px 直到采够。
         */
        int x0 = 0, y0 = 0, x1 = 0, y1 = 0;
        int ringCnt = 0;
        List<float[]> inner = new ArrayList<>();
        for (int pad : new int[]{20, 60, 100}) {
            x0 = Math.max(0, box.x - pad);
            y0 = Math.max(0, box.y - pad);
            x1 = Math.min(w, box.x + box.width + pad);
            y1 = Math.min(h, box.y + box.height + pad);
            ringCnt = 0;
            inner.clear();
            for (int y = y0; y < y1; y++)
                for (int x = x0; x < x1; x++) {
                    int i = y * w + x;
                    if (mask[i] == 0) {
                        ringCnt++;
                    } else if (deepInside(mask, w, h, x, y, 4) && inner.size() < 4000) {
                        inner.add(new float[]{cur[y][x][0], cur[y][x][1], cur[y][x][2]});
                    }
                }
            if (ringCnt >= 120) break;
        }
        if (ringCnt < 120 || inner.size() < 80) return;
        float[] im = median(inner);
        /*
         * 字缝基准闸：框内未被掩膜覆盖的「字缝」和填充区共享同一块背景，是最可信的
         * 参照。若填充中位色已与字缝对上（差 < 18），说明 LaMa 重建本身正确，
         * 任何场校正都只会被 ±20 边界条带里的「框外异色」（如标题上方的暗天花板）
         * 带偏——直接不动。字缝太少（胖掩膜盖满整框）时才退回边界条带做参照。
         */
        List<float[]> gaps = new ArrayList<>();
        for (int y = box.y; y < box.y + box.height; y++)
            for (int x = box.x; x < box.x + box.width; x++)
                if (mask[y * w + x] == 0)
                    gaps.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
        float[] gm = gaps.size() >= 80 ? median(gaps) : null;
        if (gm != null) {
            /*
             * 字缝基准闸：字缝和填充共享同一块背景，是最可信的参照。
             * 两者已对上（差 < 15）说明 LaMa 重建本身正确，任何场校正都只会被
             * 边界条带里的「框外异色」带偏——直接不动。
             * 注意闸的是「中位差」而不是「场中心差」：后者是全局量，会把
             * 笔画偏暗但整体均值巧合抵消的框（详情-4 标题行）漏掉。
             */
            double gapDiff = 0;
            for (int c = 0; c < 3; c++) gapDiff += Math.abs(gm[c] - im[c]);
            if (gapDiff < 15) return;
        }
        /*
         * 归一化卷积目标场：field(p) = blur(src × 环带) / blur(环带)。
         * 早期用「格子均值 + 空格扩散」的场会被框外远处的暗色格子污染
         * （详情-3 标题行下方过渡带、右侧沙发把已经正确的白填充压暗 18 级）；
         * 归一化卷积按距离局部化，只有掩膜附近的真实环带参与，近处样本主导。
         */
        float[][] ringW = new float[h][w];
        float[][][] ringC = new float[h][w][3];
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                if (mask[y * w + x] != 0) continue;
                ringW[y][x] = 1f;
                for (int c = 0; c < 3; c++) ringC[y][x][c] = src[y][x][c];
            }
        ringW = boxBlur3(ringW, 25.0);
        ringC = gaussian(ringC, w, h, 25.0);
        // shift 场 = 目标场 − 内部中位色（场本身已平滑，无需再模糊）
        float[][][] shiftF = new float[h][w][3];
        float cx = Math.max(x0, Math.min(x1 - 1, box.x + box.width / 2f));
        float cy = Math.max(y0, Math.min(y1 - 1, box.y + box.height / 2f));
        double mag = 0;
        for (int c = 0; c < 3; c++) {
            float t = ringW[(int) cy][(int) cx] > 1e-3f
                    ? ringC[(int) cy][(int) cx][c] / Math.max(1e-3f, ringW[(int) cy][(int) cx]) : im[c];
            mag += Math.abs(t - im[c]);
        }
        if (gm == null && mag < 10) return;   // 无字缝可用时才看场中心；有字缝则字缝闸已判定
        if (props.isVerbose()) log.info("[fog] {} im=({},{},{}) 场中心=({},{},{})",
                box, (int) im[0], (int) im[1], (int) im[2],
                (int) (ringC[(int) cy][(int) cx][0] / Math.max(1e-3f, ringW[(int) cy][(int) cx])),
                (int) (ringC[(int) cy][(int) cx][1] / Math.max(1e-3f, ringW[(int) cy][(int) cx])),
                (int) (ringC[(int) cy][(int) cx][2] / Math.max(1e-3f, ringW[(int) cy][(int) cx])));
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                float wt = ringW[y][x];
                for (int c = 0; c < 3; c++) {
                    float t = wt > 1e-3f ? ringC[y][x][c] / Math.max(1e-3f, wt) : im[c];
                    shiftF[y][x][c] = Math.max(-70f, Math.min(70f, t - im[c]));
                }
            }
        float[] w8 = feather(mask, w, h, 3.0);
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                float a = Math.min(1f, w8[i] * 1.6f);
                if (a <= 0) continue;
                for (int c = 0; c < 3; c++) {
                    float s = Math.max(-60f, Math.min(60f, shiftF[y][x][c]));
                    cur[y][x][c] = clamp(cur[y][x][c] + s * a);
                }
            }
    }

    /**
     * 判断字形掩膜是否整体取反了（白字压在实心图形上时的典型失败）。
     *
     * <p>判据：取框内侧一圈像素的中位色，看它更接近「掩膜区」还是「非掩膜区」的平均色。
     * 正常文本框边框是背景色，靠近非掩膜区；一旦相反，说明图形被当成了笔画。</p>
     */
    private boolean invertedMask(byte[] base, float[][][] src, int w, int h, Rectangle box) {
        if (box.width < 24 || box.height < 18) return false;
        int pad = 3;
        List<float[]> border = new ArrayList<>();
        for (int x = box.x + pad; x < box.x + box.width - pad; x += 2) {
            border.add(new float[]{src[box.y + pad][x][0], src[box.y + pad][x][1], src[box.y + pad][x][2]});
            int yb = box.y + box.height - 1 - pad;
            border.add(new float[]{src[yb][x][0], src[yb][x][1], src[yb][x][2]});
        }
        for (int y = box.y + pad; y < box.y + box.height - pad; y += 2) {
            border.add(new float[]{src[y][box.x + pad][0], src[y][box.x + pad][1], src[y][box.x + pad][2]});
            int xr = box.x + box.width - 1 - pad;
            border.add(new float[]{src[y][xr][0], src[y][xr][1], src[y][xr][2]});
        }
        if (border.size() < 40) return false;
        float[] b = median(border);

        double[] m = new double[3], r = new double[3];
        long mc = 0, rc = 0;
        for (int y = box.y; y < box.y + box.height; y++)
            for (int x = box.x; x < box.x + box.width; x++) {
                int i = y * w + x;
                if (base[i] != 0) {
                    m[0] += src[y][x][0]; m[1] += src[y][x][1]; m[2] += src[y][x][2]; mc++;
                } else {
                    r[0] += src[y][x][0]; r[1] += src[y][x][1]; r[2] += src[y][x][2]; rc++;
                }
            }
        long total = (long) box.width * box.height;
        if (mc < total * 0.3 || rc < total * 0.15) return false;
        m[0] /= mc; m[1] /= mc; m[2] /= mc;
        r[0] /= rc; r[1] /= rc; r[2] /= rc;
        double dm = Math.sqrt(sq((float) (b[0] - m[0]), (float) (b[1] - m[1]), (float) (b[2] - m[2])));
        double dr = Math.sqrt(sq((float) (b[0] - r[0]), (float) (b[1] - r[1]), (float) (b[2] - r[2])));
        return dm + 12 < dr;
    }

    /** 把掩膜在框内取反：原判据选中的是图形，这里改选图形里的字。 */
    private byte[] invertInBox(byte[] base, int w, int h, Rectangle box) {
        byte[] out = new byte[w * h];
        for (int y = box.y; y < box.y + box.height; y++)
            for (int x = box.x; x < box.x + box.width; x++) {
                int i = y * w + x;
                if (base[i] == 0) out[i] = 1;
            }
        return out;
    }

    /**
     * 把「膨胀出来的掩膜」裁回同一个色块里。
     *
     * <p>字形掩膜 {@code base} 本身必须全保留（字一定得擦掉），但为了吃干净抗锯齿和辉光
     * 而膨胀出来的像素，只在它与环带主色足够接近时才保留。这样掩膜不会越过胶囊/徽章/标题条
     * 的边界爬进白卡片，填充色也就不会被白色拉亮。</p>
     */
    private byte[] clipGrowthToColor(byte[] base, byte[] grown, float[][][] src,
                                     int w, int h, Rectangle box) {
        int x0 = Math.max(0, box.x - 24), y0 = Math.max(0, box.y - 24);
        int x1 = Math.min(w, box.x + box.width + 24), y1 = Math.min(h, box.y + box.height + 24);
        List<float[]> ring = new ArrayList<>();
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                if (base[y * w + x] != 0) continue;
                // 取样要离笔画远一点：紧贴开口的 2–6px 全是抗锯齿中间色，会把主色拉灰
                if (!nearMask(base, w, h, x, y, 14) || nearMask(base, w, h, x, y, 7)) continue;
                ring.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
            }
        if (ring.size() < 80) return grown;
        float[] med = median(ring);
        // 环带里若混进另一块底色（比如白卡片），先剔掉离主色太远的样本再取一次中位
        List<float[]> keep = new ArrayList<>();
        for (float[] c : ring)
            if (Math.sqrt(sq(c[0] - med[0], c[1] - med[1], c[2] - med[2])) < 60) keep.add(c);
        med = keep.size() >= 60 ? median(keep) : med;
        byte[] out = base.clone();
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                int i = y * w + x;
                if (grown[i] == 0 || out[i] != 0) continue;
                double d = Math.sqrt(sq(src[y][x][0] - med[0], src[y][x][1] - med[1], src[y][x][2] - med[2]));
                if (d < 26) out[i] = 1;
            }
        return out;
    }

    private double ringStd(float[][][] src, byte[] mask, int w, int h) {
        List<float[]> cols = new ArrayList<>();
        for (int y = 2; y < h - 2; y++)
            for (int x = 2; x < w - 2; x++) {
                if (mask[y * w + x] != 0) continue;
                if (!nearMask(mask, w, h, x, y, 18)) continue;
                cols.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
            }
        if (cols.size() < 200) return 999;
        float[] med = median(cols);
        List<float[]> keep = new ArrayList<>();
        for (float[] c : cols)
            if (Math.sqrt(sq(c[0] - med[0], c[1] - med[1], c[2] - med[2])) < 22) keep.add(c);
        if (keep.size() < 100) return 999;
        double std = 0;
        for (int c = 0; c < 3; c++) {
            double mean = 0;
            for (float[] v : keep) mean += v[c];
            mean /= keep.size();
            double ss = 0;
            for (float[] v : keep) ss += (v[c] - mean) * (v[c] - mean);
            std += Math.sqrt(ss / keep.size());
        }
        return std / 3;
    }

    /** 掩膜外侧环带的中位亮度（0~255），用于判断背景是深/中色还是亮色。 */
    private double ringLum(float[][][] src, byte[] mask, int w, int h) {
        List<Float> lums = new ArrayList<>();
        for (int y = 2; y < h - 2; y++)
            for (int x = 2; x < w - 2; x++) {
                if (mask[y * w + x] != 0) continue;
                if (!nearMask(mask, w, h, x, y, 18)) continue;
                lums.add(0.299f * src[y][x][0] + 0.587f * src[y][x][1] + 0.114f * src[y][x][2]);
            }
        if (lums.isEmpty()) return 255;
        lums.sort(Float::compare);
        return lums.get(lums.size() / 2);
    }

    private boolean nearMask(byte[] mask, int w, int h, int x, int y, int r) {        for (int dy = -r; dy <= r; dy += 3) {
            int ny = y + dy;
            if (ny < 0 || ny >= h) continue;
            for (int dx = -r; dx <= r; dx += 3) {
                int nx = x + dx;
                if (nx < 0 || nx >= w) continue;
                if (mask[ny * w + nx] != 0) return true;
            }
        }
        return false;
    }

    /** 窗口内解 Laplace 方程；掩膜触到窗口边界时放弃（边界必须是真实像素） */
    private boolean harmonicFill(float[][][] src, float[][][] cur, byte[] mask, int w, int h, Rectangle box) {
        int grow = 26;
        int x0 = Math.max(0, box.x - grow), y0 = Math.max(0, box.y - grow);
        int x1 = Math.min(w, box.x + box.width + grow), y1 = Math.min(h, box.y + box.height + grow);
        if (x0 == 0 && y0 == 0 && x1 == w && y1 == h) return false;
        for (int x = x0; x < x1; x++) if (mask[y0 * w + x] != 0 || mask[(y1 - 1) * w + x] != 0) return false;
        for (int y = y0; y < y1; y++) if (mask[y * w + x0] != 0 || mask[y * w + x1 - 1] != 0) return false;

        int rw = x1 - x0, rh = y1 - y0;
        float[][][] buf = new float[rh][rw][3];
        int[] idx = new int[rw * rh];
        int n = 0;
        for (int y = 0; y < rh; y++)
            for (int x = 0; x < rw; x++) {
                System.arraycopy(cur[y0 + y][x0 + x], 0, buf[y][x], 0, 3);
                if (mask[(y0 + y) * w + x0 + x] != 0) idx[n++] = y * rw + x;
            }
        if (n == 0) return false;

        /*
         * 初值用「归一化卷积」：只在已知像素上做加权平均，孔内取到的是最近的真实
         * 背景色（墙白→白、头发旁→深），比全局中位色可靠得多。
         * 直接拿全局中位色当起点会把大块区域涂成灰带 —— 这是必须避免的。
         */
        float[][] wKnown = new float[rh][rw];
        float[][] sr = new float[rh][rw], sg = new float[rh][rw], sb = new float[rh][rw];
        for (int y = 0; y < rh; y++)
            for (int x = 0; x < rw; x++) {
                if (mask[(y0 + y) * w + x0 + x] != 0) continue;
                wKnown[y][x] = 1f;
                sr[y][x] = cur[y0 + y][x0 + x][0];
                sg[y][x] = cur[y0 + y][x0 + x][1];
                sb[y][x] = cur[y0 + y][x0 + x][2];
            }
        double sigmaInit = 24;
        float[][] den = boxBlur3(wKnown, sigmaInit);
        float[][] br = boxBlur3(sr, sigmaInit);
        float[][] bg2 = boxBlur3(sg, sigmaInit);
        float[][] bb = boxBlur3(sb, sigmaInit);
        for (int i = 0; i < n; i++) {
            int p = idx[i], y = p / rw, x = p % rw;
            float d = Math.max(den[y][x], 1e-3f);
            buf[y][x][0] = br[y][x] / d;
            buf[y][x][1] = bg2[y][x] / d;
            buf[y][x][2] = bb[y][x] / d;
        }

        for (int it = 0; it < 160; it++) {
            for (int i = 0; i < n; i++) {
                int p = idx[i], y = p / rw, x = p % rw;
                for (int c = 0; c < 3; c++) {
                    buf[y][x][c] = (buf[Math.max(0, y - 1)][x][c] + buf[Math.min(rh - 1, y + 1)][x][c]
                            + buf[y][Math.max(0, x - 1)][c] + buf[y][Math.min(rw - 1, x + 1)][c]) * 0.25f;
                }
            }
        }
        for (int i = 0; i < n; i++) {
            int p = idx[i];
            System.arraycopy(buf[p / rw][p % rw], 0, cur[y0 + p / rw][x0 + p % rw], 0, 3);
        }
        return true;
    }

    // ==================================================== C. 纹理背景（LaMa 原生窗口）

    private void lamaFill(float[][][] cur, byte[] mask, int w, int h, Rectangle box) {
        int size = props.getWindowSize();
        int stride = props.getWindowStride();
        List<int[]> windows = windowsFor(box, w, h, size, stride, 24);

        double[][] acc = new double[h][w];
        double[][] acc1 = new double[h][w];
        double[][] acc2 = new double[h][w];
        double[][] wsum = new double[h][w];

        for (int[] win : windows) {
            int wx = win[0], wy = win[1];
            float[][][] sub = crop(cur, w, h, wx, wy, size, size);
            byte[] tm = cropMask(mask, w, h, wx, wy, size, size);
            if (count(tm) == 0) continue;

            BufferedImage winImg = toImage(sub, size, size);
            float[] m01 = new float[size * size];
            for (int i = 0; i < m01.length; i++) m01[i] = tm[i] != 0 ? 1f : 0f;

            BufferedImage reconImg = lama.inpaintWindowNative(winImg, m01);
            float[][][] recon = toFloat(reconImg);
            float[][][] harm = props.isHarmonize() ? harmonize(sub, recon, tm, size) : recon;

            double sigma = size * 0.42;
            double denom = 2 * sigma * sigma;
            for (int y = 0; y < size; y++)
                for (int x = 0; x < size; x++) {
                    if (tm[y * size + x] == 0) continue;
                    int gx = wx + x, gy = wy + y;
                    if (gx >= w || gy >= h) continue;
                    double wt = Math.exp(-((x - size / 2.0) * (x - size / 2.0)
                            + (y - size / 2.0) * (y - size / 2.0)) / denom);
                    acc[gy][gx] += harm[y][x][0] * wt;
                    acc1[gy][gx] += harm[y][x][1] * wt;
                    acc2[gy][gx] += harm[y][x][2] * wt;
                    wsum[gy][gx] += wt;
                }
        }
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                if (wsum[y][x] <= 0) continue;
                cur[y][x][0] = (float) (acc[y][x] / wsum[y][x]);
                cur[y][x][1] = (float) (acc1[y][x] / wsum[y][x]);
                cur[y][x][2] = (float) (acc2[y][x] / wsum[y][x]);
            }
    }

    /**
     * 色差调和：必须在「模型原始重建结果」上取环带 diff = 原图 - 重建，
     * 若在已经合成好的图上取环带，diff 恒为 0，淡字影永远消不掉。
     */
    private float[][][] harmonize(float[][][] orig, float[][][] recon, byte[] mask, int size) {
        int w = size, h = size;
        byte[] ring = dilate(mask, w, h, 11);
        List<float[]> vals = new ArrayList<>();
        List<float[]> xys = new ArrayList<>();
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                if (ring[y * w + x] == 0 || mask[y * w + x] != 0) continue;
                vals.add(new float[]{orig[y][x][0] - recon[y][x][0],
                        orig[y][x][1] - recon[y][x][1],
                        orig[y][x][2] - recon[y][x][2]});
                xys.add(new float[]{x, y});
            }
        if (vals.size() < 30) return recon;

        float[] med = median(vals);
        double[] dists = new double[vals.size()];
        for (int i = 0; i < vals.size(); i++) {
            float[] v = vals.get(i);
            dists[i] = Math.sqrt(sq(v[0] - med[0], v[1] - med[1], v[2] - med[2]));
        }
        double medDist = median(dists);
        double mad = medianAbsDev(dists, medDist) + 1e-6;
        double thr = Math.max(8.0, 3.0 * mad + 4);

        List<float[]> kv = new ArrayList<>(), kxy = new ArrayList<>();
        for (int i = 0; i < vals.size(); i++)
            if (dists[i] < thr) { kv.add(vals.get(i)); kxy.add(xys.get(i)); }
        if (kv.size() < 20) return recon;

        float[] xs = new float[kv.size()], ys = new float[kv.size()];
        float[][] v2 = new float[kv.size()][];
        for (int i = 0; i < kv.size(); i++) {
            xs[i] = kxy.get(i)[0];
            ys[i] = kxy.get(i)[1];
            v2[i] = kv.get(i);
        }
        double[] coef = planeFit(xs, ys, v2);

        // 残差在孔内扩散（线性 0.5 倍），负责非线性明暗
        float[][][] resid = new float[h][w][3];
        boolean[] known = new boolean[w * h];
        float[] rmean = new float[3];
        int kn = 0;
        for (int i = 0; i < kv.size(); i++) {
            int gx = (int) xs[i], gy = (int) ys[i];
            known[gy * w + gx] = true;
            float[] pl = planeEval(coef, xs[i], ys[i]);
            for (int c = 0; c < 3; c++) {
                resid[gy][gx][c] = kv.get(i)[c] - pl[c];
                rmean[c] += resid[gy][gx][c];
            }
            kn++;
        }
        if (kn > 0) for (int c = 0; c < 3; c++) rmean[c] /= kn;

        List<Integer> hole = new ArrayList<>();
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++)
                if (mask[y * w + x] != 0 && !known[y * w + x]) {
                    hole.add(y * w + x);
                    for (int c = 0; c < 3; c++) resid[y][x][c] = rmean[c];
                }
        for (int it = 0; it < 60; it++) {
            for (int p : hole) {
                int y = p / w, x = p % w;
                for (int c = 0; c < 3; c++) {
                    resid[y][x][c] = (resid[Math.max(0, y - 1)][x][c] + resid[Math.min(h - 1, y + 1)][x][c]
                            + resid[y][Math.max(0, x - 1)][c] + resid[y][Math.min(w - 1, x + 1)][c]) * 0.25f;
                }
            }
        }

        float[][][] out = new float[h][w][3];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                float[] pl = planeEval(coef, x, y);
                for (int c = 0; c < 3; c++)
                    out[y][x][c] = clamp(recon[y][x][c] + pl[c] + 0.5f * resid[y][x][c]);
            }
        return out;
    }

    private List<int[]> windowsFor(Rectangle box, int w, int h, int size, int stride, int margin) {
        List<int[]> out = new ArrayList<>();
        int x0 = Math.max(0, box.x - margin), y0 = Math.max(0, box.y - margin);
        int x1 = Math.min(w, box.x + box.width + margin), y1 = Math.min(h, box.y + box.height + margin);
        List<Integer> xs = new ArrayList<>();
        if (x1 - x0 <= size) xs.add(x0);
        else {
            for (int v = x0; v <= x1 - size; v += stride) xs.add(v);
            xs.add(x1 - size);
        }
        List<Integer> ys = new ArrayList<>();
        if (y1 - y0 <= size) ys.add(y0);
        else {
            for (int v = y0; v <= y1 - size; v += stride) ys.add(v);
            ys.add(y1 - size);
        }
        for (int wy : ys)
            for (int wx : xs)
                out.add(new int[]{Math.min(Math.max(0, wx), Math.max(0, w - size)),
                        Math.min(Math.max(0, wy), Math.max(0, h - size))});
        return out;
    }

    // ==================================================== 颗粒匹配

    private void grain(float[][][] src, float[][][] filled, byte[] mask, int w, int h) {
        byte[] outer = dilate(mask, w, h, 25);
        byte[] inner = dilate(mask, w, h, 7);
        float[][][] blur = gaussian(src, w, h, 1);
        List<Double> hp = new ArrayList<>();
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int i = y * w + x;
                if (outer[i] == 0 || inner[i] != 0) continue;
                for (int c = 0; c < 3; c++) hp.add((double) (src[y][x][c] - blur[y][x][c]));
            }
        if (hp.size() < 100) return;
        double mean = 0;
        for (double v : hp) mean += v;
        mean /= hp.size();
        double ss = 0;
        for (double v : hp) ss += (v - mean) * (v - mean);
        double sig = Math.max(0.5, Math.min(4.0, Math.sqrt(ss / hp.size())));

        Random rnd = new Random(3);
        float[][] noise = new float[h][w];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) noise[y][x] = (float) (rnd.nextGaussian() * sig);
        float[][] nb = boxBlur3(noise, 2.0);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) noise[y][x] -= nb[y][x];

        float[] alpha = feather(mask, w, h, 1.4);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                float a = alpha[y * w + x];
                if (a <= 0) continue;
                for (int c = 0; c < 3; c++) filled[y][x][c] = clamp(filled[y][x][c] + noise[y][x] * a);
            }
    }

    // ==================================================== 掩膜构建

    /** 笔画掩膜：环带背景估计（Lab）+ 距离场 Otsu + 反锯齿软带 + 外扩到纯背景 */
    private byte[] strokeMask(float[][][] img, int w, int h, Rectangle box, int pad) {
        int x0 = Math.max(0, box.x - pad), y0 = Math.max(0, box.y - pad);
        int x1 = Math.min(w, box.x + box.width + pad), y1 = Math.min(h, box.y + box.height + pad);
        int rw = x1 - x0, rh = y1 - y0;
        if (rw <= 0 || rh <= 0) return new byte[w * h];

        // 环带背景（Lab 中位色）
        List<float[]> ringPix = new ArrayList<>();
        int strip = 6;
        for (int y = Math.max(0, y0 - strip); y < y0; y++)
            for (int x = x0; x < x1; x++) ringPix.add(lab(img[y][x]));
        for (int y = y1; y < Math.min(h, y1 + strip); y++)
            for (int x = x0; x < x1; x++) ringPix.add(lab(img[y][x]));
        for (int x = Math.max(0, x0 - strip); x < x0; x++)
            for (int y = y0; y < y1; y++) ringPix.add(lab(img[y][x]));
        for (int x = x1; x < Math.min(w, x1 + strip); x++)
            for (int y = y0; y < y1; y++) ringPix.add(lab(img[y][x]));
        if (ringPix.isEmpty()) return new byte[w * h];
        float[] bg = median(ringPix);

        float[] d = new float[rw * rh];
        float dmin = Float.MAX_VALUE, dmax = -Float.MAX_VALUE;
        for (int y = 0; y < rh; y++)
            for (int x = 0; x < rw; x++) {
                float[] lab = lab(img[y0 + y][x0 + x]);
                float dist = (float) Math.sqrt(sq(lab[0] - bg[0], lab[1] - bg[1], lab[2] - bg[2]));
                d[y * rw + x] = dist;
                dmin = Math.min(dmin, dist);
                dmax = Math.max(dmax, dist);
            }
        // 距离场归一化到 0..255（与 Otsu 的 256 桶对齐，也便于设绝对下限）
        float span = Math.max(1e-4f, dmax - dmin);
        byte[] d8 = new byte[rw * rh];
        for (int i = 0; i < d.length; i++) d8[i] = (byte) Math.round((d[i] - dmin) / span * 255f);

        int t = Math.max(otsu(d8), 45);

        byte[] m = new byte[rw * rh];
        for (int i = 0; i < d8.length; i++) if ((d8[i] & 0xFF) > t) m[i] = 1;
        byte[] dil3 = dilate(m, rw, rh, 3);
        for (int i = 0; i < d8.length; i++)
            if ((d8[i] & 0xFF) > 0.55f * t && dil3[i] != 0) m[i] = 1;

        byte[] full = new byte[w * h];
        for (int y = 0; y < rh; y++)
            for (int x = 0; x < rw; x++)
                if (m[y * rw + x] != 0) full[(y0 + y) * w + (x0 + x)] = 1;
        return full;
    }

    private float[] lab(float[] rgb) {
        double r = rgb[0] / 255.0, g = rgb[1] / 255.0, b = rgb[2] / 255.0;
        r = r <= 0.04045 ? r / 12.92 : Math.pow((r + 0.055) / 1.055, 2.4);
        g = g <= 0.04045 ? g / 12.92 : Math.pow((g + 0.055) / 1.055, 2.4);
        b = b <= 0.04045 ? b / 12.92 : Math.pow((b + 0.055) / 1.055, 2.4);
        double X = (r * 0.4124 + g * 0.3576 + b * 0.1805) / 0.95047;
        double Y = (r * 0.2126 + g * 0.7152 + b * 0.0722);
        double Z = (r * 0.0193 + g * 0.1192 + b * 0.9505) / 1.08883;
        double fx = labF(X), fy = labF(Y), fz = labF(Z);
        return new float[]{(float) (116 * fy - 16) * 2.55f,
                (float) (500 * (fx - fy)) + 128f,
                (float) (200 * (fy - fz)) + 128f};
    }

    private static double labF(double t) {
        return t > 0.008856 ? Math.cbrt(t) : (7.787 * t + 16.0 / 116.0);
    }

    private int otsu(byte[] gray) {
        int[] hist = new int[256];
        for (byte b : gray) hist[b & 0xFF]++;
        int total = gray.length;
        double sum = 0;
        for (int i = 0; i < 256; i++) sum += (double) i * hist[i];
        double sumB = 0, maxVar = -1;
        int wB = 0, best = 0;
        for (int i = 0; i < 256; i++) {
            wB += hist[i];
            if (wB == 0) continue;
            int wF = total - wB;
            if (wF == 0) break;
            sumB += (double) i * hist[i];
            double mB = sumB / wB, mF = (sum - sumB) / wF;
            double var = (double) wB * wF * (mB - mF) * (mB - mF);
            if (var > maxVar) { maxVar = var; best = i; }
        }
        return best;
    }

    /**
     * 局部平滑度图：只在掩膜外的真实像素上做归一化卷积，得到每点的邻域标准差。
     * 用于判断某个被擦像素该走「调和填充」（墙面、渐变）还是「LaMa 重建」（头发、木纹）。
     */
    private boolean[] smoothMap(float[][][] src, byte[] mask, int w, int h, int radius, double thr) {
        float[][] known = new float[h][w];
        float[][] sr = new float[h][w], sg = new float[h][w], sb = new float[h][w];
        float[][] sq = new float[h][w];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                if (mask[y * w + x] != 0) continue;
                known[y][x] = 1f;
                float r = src[y][x][0], g = src[y][x][1], b = src[y][x][2];
                sr[y][x] = r;
                sg[y][x] = g;
                sb[y][x] = b;
                sq[y][x] = (r * r + g * g + b * b) / 3f;
            }
        float[][] den = boxBlur3(known, radius / 2.0);
        float[][] mr = boxBlur3(sr, radius / 2.0);
        float[][] mg = boxBlur3(sg, radius / 2.0);
        float[][] mb = boxBlur3(sb, radius / 2.0);
        float[][] m2 = boxBlur3(sq, radius / 2.0);
        boolean[] smooth = new boolean[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                float d = Math.max(den[y][x], 1e-3f);
                float r = mr[y][x] / d, g = mg[y][x] / d, b = mb[y][x] / d;
                float meanSq = m2[y][x] / d;
                float mean = (r * r + g * g + b * b) / 3f;
                float var = Math.max(0f, meanSq - mean);
                smooth[y * w + x] = Math.sqrt(var) < thr;
            }
        return smooth;
    }

    private static byte[] smoothMask(boolean[] smooth) {
        byte[] m = new byte[smooth.length];
        for (int i = 0; i < smooth.length; i++) m[i] = (byte) (smooth[i] ? 1 : 0);
        return m;
    }

    // ==================================================== 基础算子

    private byte[] dilate(byte[] m, int w, int h, int k) {
        if (k <= 1) return m;
        int r = k / 2;
        byte[] out = new byte[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                if (m[y * w + x] == 0) continue;
                for (int dy = -r; dy <= r; dy++) {
                    int ny = y + dy;
                    if (ny < 0 || ny >= h) continue;
                    for (int dx = -r; dx <= r; dx++) {
                        int nx = x + dx;
                        if (nx < 0 || nx >= w) continue;
                        if (dx * dx + dy * dy <= r * r + r) out[ny * w + nx] = 1;
                    }
                }
            }
        return out;
    }

    private float[] feather(byte[] m, int w, int h, double sigma) {
        float[][] f = new float[h][w];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) f[y][x] = m[y * w + x] != 0 ? 1f : 0f;
        f = boxBlur3(f, sigma);
        float[] out = new float[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) out[y * w + x] = f[y][x];
        return out;
    }

    private float[][][] gaussian(float[][][] img, int w, int h, double sigma) {
        float[][][] out = new float[h][w][3];
        for (int c = 0; c < 3; c++) {
            float[][] ch = new float[h][w];
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) ch[y][x] = img[y][x][c];
            ch = boxBlur3(ch, sigma);
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) out[y][x][c] = ch[y][x];
        }
        return out;
    }

    private float[][] boxBlur3(float[][] src, double sigma) {
        int h = src.length, w = src[0].length;
        int r = Math.max(1, (int) Math.round(sigma * 1.5));
        float[][] a = src;
        for (int pass = 0; pass < 3; pass++) {
            a = boxH(a, w, h, r);
            a = boxV(a, w, h, r);
        }
        return a;
    }

    private float[][] boxH(float[][] s, int w, int h, int r) {
        float[][] o = new float[h][w];
        for (int y = 0; y < h; y++) {
            double sum = 0;
            int n = 0;
            for (int x = -r; x <= r; x++) if (x >= 0 && x < w) { sum += s[y][x]; n++; }
            for (int x = 0; x < w; x++) {
                o[y][x] = (float) (sum / Math.max(1, n));
                int add = x + r + 1, rem = x - r;
                if (add < w) { sum += s[y][add]; n++; }
                if (rem >= 0) { sum -= s[y][rem]; n--; }
            }
        }
        return o;
    }

    private float[][] boxV(float[][] s, int w, int h, int r) {
        float[][] o = new float[h][w];
        for (int x = 0; x < w; x++) {
            double sum = 0;
            int n = 0;
            for (int y = -r; y <= r; y++) if (y >= 0 && y < h) { sum += s[y][x]; n++; }
            for (int y = 0; y < h; y++) {
                o[y][x] = (float) (sum / Math.max(1, n));
                int add = y + r + 1, rem = y - r;
                if (add < h) { sum += s[add][x]; n++; }
                if (rem >= 0) { sum -= s[rem][x]; n--; }
            }
        }
        return o;
    }

    private double[] planeFit(float[] xs, float[] ys, float[][] vals) {
        double[][] out = new double[3][];
        for (int ch = 0; ch < 3; ch++) {
            double[][] A = new double[3][3];
            double[] B = new double[3];
            for (int i = 0; i < xs.length; i++) {
                double rx = xs[i] / 100.0, ry = ys[i] / 100.0;
                double[] row = {rx, ry, 1.0};
                for (int r = 0; r < 3; r++) {
                    for (int c = 0; c < 3; c++) A[r][c] += row[r] * row[c];
                    B[r] += row[r] * vals[i][ch];
                }
            }
            out[ch] = solve3(A, B);
        }
        return new double[]{out[0][0], out[0][1], out[0][2],
                out[1][0], out[1][1], out[1][2],
                out[2][0], out[2][1], out[2][2]};
    }

    private double[] solve3(double[][] A, double[] b) {
        double det = det3(A);
        if (Math.abs(det) < 1e-9) return new double[]{0, 0, b[2] / Math.max(1e-6, A[2][2])};
        double[] x = new double[3];
        for (int i = 0; i < 3; i++) {
            double[][] M = new double[3][3];
            for (int r = 0; r < 3; r++)
                for (int c = 0; c < 3; c++) M[r][c] = (c == i) ? b[r] : A[r][c];
            x[i] = det3(M) / det;
        }
        return x;
    }

    private double det3(double[][] m) {
        return m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1])
                - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0])
                + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0]);
    }

    private float[] planeEval(double[] coef, double x, double y) {
        double xx = x / 100.0, yy = y / 100.0;
        return new float[]{(float) (coef[0] * xx + coef[1] * yy + coef[2]),
                (float) (coef[3] * xx + coef[4] * yy + coef[5]),
                (float) (coef[6] * xx + coef[7] * yy + coef[8])};
    }

    private static float[] median(List<float[]> cols) {
        int n = cols.size();
        float[] out = new float[3];
        for (int c = 0; c < 3; c++) {
            float[] v = new float[n];
            for (int i = 0; i < n; i++) v[i] = cols.get(i)[c];
            Arrays.sort(v);
            out[c] = n % 2 == 1 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2;
        }
        return out;
    }

    private static double median(double[] a) {
        double[] c = a.clone();
        Arrays.sort(c);
        int n = c.length;
        return n == 0 ? 0 : (n % 2 == 1 ? c[n / 2] : (c[n / 2 - 1] + c[n / 2]) / 2);
    }

    private static double medianAbsDev(double[] a, double med) {
        double[] d = new double[a.length];
        for (int i = 0; i < a.length; i++) d[i] = Math.abs(a[i] - med);
        return median(d);
    }

    private static float[][][] crop(float[][][] src, int w, int h, int x0, int y0, int cw, int ch) {
        float[][][] out = new float[ch][cw][3];
        for (int y = 0; y < ch; y++)
            for (int x = 0; x < cw; x++) {
                int gx = Math.min(w - 1, x0 + x), gy = Math.min(h - 1, y0 + y);
                System.arraycopy(src[gy][gx], 0, out[y][x], 0, 3);
            }
        return out;
    }

    private static byte[] cropMask(byte[] m, int w, int h, int x0, int y0, int cw, int ch) {
        byte[] out = new byte[cw * ch];
        for (int y = 0; y < ch; y++)
            for (int x = 0; x < cw; x++) {
                int gx = Math.min(w - 1, x0 + x), gy = Math.min(h - 1, y0 + y);
                out[y * cw + x] = m[gy * w + gx];
            }
        return out;
    }

    private static float[][][] toFloat(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        float[][][] px = new float[h][w][3];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0; x < w; x++) {
                int v = row[x];
                px[y][x][0] = (v >> 16) & 0xFF;
                px[y][x][1] = (v >> 8) & 0xFF;
                px[y][x][2] = v & 0xFF;
            }
        }
        return px;
    }

    private static BufferedImage toImage(float[][][] px, int w, int h) {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int r = clampByte(px[y][x][0]), g = clampByte(px[y][x][1]), b = clampByte(px[y][x][2]);
                row[x] = (r << 16) | (g << 8) | b;
            }
            img.setRGB(0, y, w, 1, row, 0, w);
        }
        return img;
    }

    private static float[][][] copy(float[][][] src) {
        float[][][] out = new float[src.length][][];
        for (int y = 0; y < src.length; y++) {
            out[y] = new float[src[y].length][];
            for (int x = 0; x < src[y].length; x++) out[y][x] = src[y][x].clone();
        }
        return out;
    }

    private static void or(byte[] target, byte[] src) {
        for (int i = 0; i < target.length; i++) if (src[i] != 0) target[i] = 1;
    }

    private static int count(byte[] m) {
        int n = 0;
        for (byte b : m) if (b != 0) n++;
        return n;
    }

    private static int clampByte(float v) {
        int i = Math.round(v);
        return i < 0 ? 0 : Math.min(255, i);
    }

    private static float clamp(float v) {
        return v < 0 ? 0 : Math.min(255, v);
    }

    private static double sq(double a, double b, double c) { return a * a + b * b + c * c; }
}












