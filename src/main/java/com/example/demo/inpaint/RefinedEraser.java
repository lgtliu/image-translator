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
        log.info("RefineEraser 初始化：maskGrow={} photoMask={} spread={} minArea={} minHeight={}",
                props.getMaskGrow(), props.isMaskPhotoEnabled(), props.getMaskPhotoSpread(),
                props.getMaskPhotoMinArea(), props.getMaskPhotoMinHeight());
    }

    /** 擦除全部文本框，返回与入参同尺寸的新图（原图对象不被修改） */
    public BufferedImage erase(BufferedImage source, List<Rectangle> boxes) {
        return erase(source, boxes, 0);
    }

    /**
     * 带额外膨胀的擦除入口（InpaintGate 二次修复专用）。
     *
     * <p>历史缺陷：门禁在二次修复时把 extraDilation 传给旧 lama 路径，
     * 但 refine 分支调用的是本类两参方法，参数被静默丢弃。由于同一张图、
     * 同一组框、同一套阈值会算出字节级相同的结果，二次修复等于空转，
     * 既救不回任何残留块，还白白多付一次推理耗时。本重载把额外膨胀
     * 计入有效 maskGrow，让重擦真正覆盖笔画外沿的 JPEG 光晕。</p>
     *
     * @param extraDilation 追加到 maskGrow 的像素数；0 表示与首遍完全一致
     */
    public BufferedImage erase(BufferedImage source, List<Rectangle> boxes, int extraDilation) {
        return erase(source, boxes, extraDilation, null);
    }

    /**
     * 擦除并可选导出「实际参与重绘」的掩膜，供 mask 调参与目检使用。
     *
     * @param maskOut 长度必须为 width×height；非空时写入最终掩膜（255=重绘，0=保留原像素）。
     *                只读诊断用途，不改变擦除结果。
     */
    public BufferedImage erase(BufferedImage source, List<Rectangle> boxes, int extraDilation,
                               byte[] maskOut) {
        long timeoutMs = Math.max(0, props.getLamaTimeoutMs());
        long timeoutNanos = timeoutMs > 0 ? timeoutMs * 1_000_000L : Long.MAX_VALUE;
        return eraseInternal(source, boxes, extraDilation, maskOut, timeoutNanos);
    }

    private BufferedImage eraseInternal(BufferedImage source, List<Rectangle> boxes,
                                        int extraDilation, byte[] maskOut, long timeoutNanos) {
        int w = source.getWidth();
        int h = source.getHeight();
        int grow = Math.max(0, props.getMaskGrow() + Math.max(0, extraDilation));
        float[][][] px = toFloat(source);
        float[][][] cur = copy(px);
        byte[] all = new byte[w * h];
        byte[] allLama = new byte[w * h];    // LaMa 填过的区域：内容生成模型，与饱和小框重叠时不可信
        byte[] textured = new byte[w * h];   // 只有走模型重建的区域才值得补颗粒感
        List<String> methods = new ArrayList<>();

        Rectangle imageBounds = new Rectangle(0, 0, w, h);
        // 每个框的外扩矩形（±35 = 饱和外扩 28 + 裁剪 7）：row-interp 的端点搜索
        // 要跳过「后续待处理框」的外扩区，否则端点会采到它们尚未擦除的图形
        List<Rectangle> dilatedRects = new ArrayList<>();
        for (Rectangle raw : boxes) {
            Rectangle b = raw.intersection(imageBounds);
            dilatedRects.add(new Rectangle(b.x - 35, b.y - 35,
                    b.width + 70, b.height + 70));
        }
        int boxIndex = -1;
        for (Rectangle raw : boxes) {
            boxIndex++;
            Rectangle box = raw.intersection(imageBounds);
            if (box.width < 4 || box.height < 4) continue;
            // P1-4：每个擦除框独立计算 LaMa 截止时间，避免前面的框吃掉后面框的预算
            long deadlineNanos = timeoutNanos == Long.MAX_VALUE
                    ? Long.MAX_VALUE
                    : System.nanoTime() + timeoutNanos;
            boolean photo = isPhotoBox(px, w, h, box);
            byte[] base = strokeMask(px, w, h, box, 4, photo);
            /*
             * 白字压在实心图形上（VS 圆标、深色徽章）时，环带取样会把框外的白卡片算进来，
             * 判据整体反过来：图形被当笔画、字被当背景，擦完只剩一块淡紫疙瘩。
             * 用「框内边框色更接近哪一侧」做翻转检测，反相时重新取字；
             * 这类框一律交给 LaMa 重建图形本身（纯色填充会把圆标的边角当底色）。
             */
            boolean inverted = invertedMask(base, px, w, h, box);
            if (inverted) base = invertInBox(base, w, h, box);
            /*
             * 2026-11-30 擦除残留根因修复：
             * 深色字压在灰色徽章/图标上时，字形掩膜只选中了徽章的浅色底，字身
             * （深色笔画）被当成背景留在掩膜外。LaMa 把未入掩膜的字身当作真实
             * 像素参与重建，擦完就剩一块黑色疙瘩（森宝详情-1「良」标签实测）。
             * 这里先补「被掩膜包围的封闭空洞」：徽章内被浅色边圈住的黑字、
             * 字腔（口/日/O 的内部）都会被一起纳入擦除范围。
             * 为免把商品/大图标整块吞掉，回填面积上限取框面积的 45%。
             */
            int baseBeforeHoles = count(base);
            byte[] holeFilled = fillHoles(base, w, h, box);
            int holeAdded = count(holeFilled) - baseBeforeHoles;
            long holeBoxArea = (long) box.width * box.height;
            // 小徽章/小标签的字身可能占掉大半框，放大回填上限；大框仍收紧，避免吞商品
            double holeCap = holeBoxArea <= 6000 ? 0.8 : 0.45;
            if (holeAdded > 0 && holeAdded <= Math.max(24, (int) (holeBoxArea * holeCap))) {
                base = holeFilled;
                if (props.isVerbose()) log.info("[mask-holes] {} +{} px", box, holeAdded);
            }
            byte[] mask = dilate(dilate(dilate(base, w, h,
                    photo ? 1 : props.getMaskGlow1()), w, h,
                    photo ? 1 : props.getMaskGlow2()), w, h,
                    (photo ? props.getMaskPhotoGrow() : grow) * 2 + 1);
            if (count(mask) == 0) continue;

            // 纯色块路径再多放 3px：白字在深色胶囊/徽章上通常带一圈辉光，按字形掩膜收不干净
            byte[] wide = dilate(mask, w, h, 15);
            // 矮行文字（标题条、胶囊、徽章）：掩膜不许出框太多，否则会越过色块边界把底色涂错
            if (box.height <= 60) {
                clipToBox(mask, w, h, box, 7);
                clipToBox(wide, w, h, box, 10);
            }

            long boxArea = (long) box.width * box.height;
            /*
             * 2026-11-30 小标签残留根因修复（森宝详情-1 第四个「良」徽章实测）：
             * OCR 行框只覆盖徽章中间一条，框内掩膜饱和（≈100%）说明整条都是
             * 图形/字身，但徽章上下沿在框外。裁剪到框 +7px 后，框外那半截徽章
             * 永远进不了掩膜，LaMa 重建完框内、框外仍留一块黑色残图。
             * 这里对「掩膜饱和的小框」解除窄裁剪并外扩，覆盖完整徽章/图标；
             * 只用于面积 ≤6000 的小标签，避免吞掉商品主体或大标题。
             */
            /*
             * 2026-11-30 平色补丁根因修复（森宝详情-1 徽章行实测）：几何填充
             * （harmonic/plane/flat 系）的采样窗口与环带都以 box 为基准，外扩后的
             * 掩膜（box±pad）会把窗口边界和环带整个吃进掩膜，导致所有跟随背景
             * 渐变的填充全部失效，只能落到 manga-LaMa——而它对大洞习惯填平色，
             * 再叠加颗粒就是在渐变底上一块边缘生硬的暗色平板。
             * 外扩时同步把填充基准框换成掩膜外接框 fbox，让几何填充重新采样到
             * 掩膜外的真实背景；未外扩的框 fbox == box，行为不变。
             */
            Rectangle fbox = box;
            boolean saturated = false;
            boolean pillErase = false;
            int inBoxMask = countInBox(mask, w, box);
            /*
             * 白描边胶囊框跟随擦除（2026-11-30 主图-4 实测）：标注 pill 的白色
             * 圆角描边在 OCR 文本框之外，能否擦净全看框相对 pill 的位置——
             * 「遥控杆」短行框距 pill 左右弧 20px+，「左侧飞微调」距弧 14px，
             * 饱和路径盲外扩 28px 以字形为核仍差几像素够不到边缘（实测右弧
             * 残留 6px），flat-inner 又有意保留标签边缘。检测环带里横贯 pill
             * 的连续亮线（竖直引线一行只占 1-2px 不会命中），命中则把 pill
             * 外接框整框并入掩膜：框内漏检行随整框一起擦掉，几何填充用扩后
             * 的 fbox 采样 pill 外真实背景。优先于饱和外扩判断。
             */
            Rectangle pill = (!photo && box.height <= 80 && boxArea <= 12000)
                    ? detectPillOutline(px, w, h, box) : null;
            if (pill != null) {
                for (int y = pill.y; y < pill.y + pill.height; y++) {
                    int rowBase = y * w;
                    for (int x = pill.x; x < pill.x + pill.width; x++) {
                        mask[rowBase + x] = 1;
                    }
                }
                wide = dilate(mask, w, h, 15);
                fbox = fbox.union(new Rectangle(pill.x - 4, pill.y - 4,
                        pill.width + 8, pill.height + 8).intersection(imageBounds));
                pillErase = true;
                // 与前置框填充重叠时跳过重复整填（同饱和外扩路径的复用逻辑）
                byte[] trust = new byte[w * h];
                for (int i = 0; i < w * h; i++) {
                    if (all[i] == 0) continue;
                    if (allLama[i] != 0 && i / w >= fbox.y) continue;
                    trust[i] = 1;
                }
                byte[] filledCore = erode(trust, w, h, 15);
                for (int i = 0; i < w * h; i++) if (filledCore[i] != 0) mask[i] = 0;
                if (props.isVerbose()) {
                    StringBuilder sb = new StringBuilder();
                    for (int y = Math.max(0, pill.y - 2); y < Math.min(h, pill.y + pill.height + 2); y++) {
                        int c = 0, mn = -1, mx = -1;
                        for (int x = Math.max(0, pill.x - 2); x < Math.min(w, pill.x + pill.width + 2); x++) {
                            if (mask[y * w + x] != 0) { c++; if (mn < 0) mn = x; mx = x; }
                        }
                        sb.append(' ').append(y).append(':').append(c)
                                .append('[').append(mn).append(',').append(mx).append(']');
                    }
                    log.info("[pill-mask] box={} pill={} rows:{}", box, pill, sb);
                }
                if (count(mask) == 0) {
                    methods.add("already-filled");
                    if (props.isVerbose()) log.info("[box] {} -> already-filled（前置框已覆盖胶囊区）", box);
                    continue;
                }
                if (props.isVerbose()) log.info("[pill-outline] {} 胶囊描边框 {} 并入擦除", box, pill);
            } else if (!photo && box.height <= 80 && boxArea <= 6000
                    && inBoxMask >= (long) (boxArea * 0.9)) {
                /*
                 * 2026-11-30 小标签残留根因修复（森宝详情-1 徽章行实测）：
                 * OCR 行框只覆盖徽章中间一条，框内掩膜饱和（≈100%）说明整条都是
                 * 图形/字身，但徽章上下沿在框外。裁剪到框 +7px 后，框外那半截
                 * 永远进不了掩膜，擦完仍留残图。对这类小框解除窄裁剪并外扩 28px
                 * 覆盖完整图形（暗对暗的图形边缘无法靠平滑度判据收缩，盲外扩
                 * 是覆盖率的下界保证）。
                 */
                int pad = 28;
                mask = dilate(mask, w, h, pad * 2 + 1);
                wide = dilate(mask, w, h, 15);
                saturated = true;
                // 掩膜先被裁到 box+7 再膨胀 pad：实际外接框是 box±(pad+7)，
                // fbox 必须按这个算，否则 harmonic/row-interp 的窗口边界仍会压进掩膜
                fbox = new Rectangle(box.x - pad - 7, box.y - pad - 7,
                        box.width + (pad + 7) * 2, box.height + (pad + 7) * 2).intersection(imageBounds);
                /*
                 * 已填区域复用（2026-11-30 森宝详情-1 徽章行实测）：相邻饱和小框的
                 * 外扩掩膜大量重叠，重复整填会在渐变上叠出第二套色调。只跳过
                 * 「可信已填核心」（向内腐蚀 7px），保留一圈重叠带由当前框重填，
                 * 避免按 all 直接裁剪时在前框锯齿边界上露出原始图形碎片。
                 * 可信 = 几何填充（调和/平面/卡片），或位于本框外接框上方的
                 * LaMa 填充。LaMa 是内容生成模型：当窗口上下文里还有未擦除的
                 * 强结构（下方瓷砖行）时会把它「延伸」进掩膜（step-003 转储实证），
                 * 与饱和框纵向重叠的 LaMa 带必须由本框的调和重填覆盖。
                 * 全部位于可信核心内则整框跳过。
                 */
                int beforeReuse = count(mask);
                byte[] trust = new byte[w * h];
                for (int i = 0; i < w * h; i++) {
                    if (all[i] == 0) continue;
                    if (allLama[i] != 0 && i / w >= fbox.y) continue;
                    trust[i] = 1;
                }
                byte[] filledCore = erode(trust, w, h, 15);
                for (int i = 0; i < w * h; i++) if (filledCore[i] != 0) mask[i] = 0;
                int remaining = count(mask);
                if (props.isVerbose() && remaining < beforeReuse) {
                    log.info("[mask-reuse] {} 与已填区域重叠，掩膜 {} -> {} px", box, beforeReuse, remaining);
                }
                if (remaining == 0) {
                    methods.add("already-filled");
                    if (props.isVerbose()) log.info("[box] {} -> already-filled（前置饱和小框已覆盖）", box);
                    continue;
                }
                if (props.isVerbose()) log.info(
                        "[mask-saturated] {} 框内掩膜已饱和，外扩 {}px 覆盖完整图形", box, pad);
            }
            /*
             * 白字压在彩色圆角标签上（柴犬详情「桌角后/房门后」）：标签本身是单色半透明块，
             * 环带却跨到标签外的商品照片，flat/plane 都会取到照片色，LaMa 又会把照片纹理
             * 拖进标签，最终留下棕色涂抹块。这里只用「框内非笔画像素」拟合标签底色，
             * 完全不信框外环带；填充范围也只到笔画外 5px，保留标签圆角和边缘。
             */
            /*
             * 纹理背景上的粗标题：整框填充（harmonic-heavy-mask/card）会抹掉科技网格/斜线纹理，
             * 而普通字形掩膜又盖不住描边粗笔画、LaMa 会留字影。专用分支：把掩膜额外膨胀
             * 12px（覆盖描边与辉光）后交给 LaMa，让它基于周围真实纹理重建，既擦净又保纹理。
             * 判据：框够大、框内非笔画区纹理明显强于环带（详见下方 heavy 分支说明）。
             */
            double innerStdEarly = innerNonStrokeStd(px, base, w, h, box);
            double ringStdEarly = ringStd(px, mask, w, h);
            double seedEarly = countInBox(base, w, box) / (double) Math.max(1, boxArea);
            boolean texturedTitle = boxArea >= 15000 && box.height >= 40 && box.height <= 220
                    && innerStdEarly > Math.max(16, ringStdEarly * 1.4)
                    && seedEarly > 0.15;
            if (texturedTitle && !photo && !inverted) {
                /*
                 * 纹理背景粗标题：strokeMask 的环带判定会把大片白字当背景（字太大时
                 * 环带采样到白字），导致字影残留。这类图背景整体偏暗、字明显偏亮，
                 * 直接用亮度阈值生成掩膜最可靠：框内亮度 > 中位色+55 的像素即笔画。
                 */
                java.util.List<Float> titleLums = new java.util.ArrayList<>();
                for (int yy = box.y; yy < box.y + box.height; yy++)
                    for (int xx = box.x; xx < box.x + box.width; xx++) {
                        float[] c = px[yy][xx];
                        titleLums.add(0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]);
                    }
                java.util.Collections.sort(titleLums);
                float titleMed = titleLums.get(titleLums.size() / 2);
                float brightCut = Math.max(95f, titleMed + 30f);
                byte[] lumMask = new byte[w * h];
                for (int yy = box.y; yy < box.y + box.height; yy++)
                    for (int xx = box.x; xx < box.x + box.width; xx++) {
                        float[] c = px[yy][xx];
                        float l = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2];
                        if (l >= brightCut) lumMask[yy * w + xx] = 1;
                    }
                // 亮度阈值只覆盖高光金属字，深色描边/渐变字身靠字形掩膜兜底；两者并集再膨胀
                or(lumMask, mask);
                byte[] wideMask = dilate(lumMask, w, h, 12);
                /*
                 * 2026-11-30 纹底抹平根因修复：
                 * 旧实现优先 harmonicFill（Laplace 插值），它只能生成大尺度明暗过渡，
                 * 无法复现科技网格/斜线这类结构性纹理。大字标题的笔画几乎占满整框，
                 * Laplace 解会把整片六边形网格抹成光滑色板（森宝详情-1「强国雄风」实测），
                 * 也就是用户看到的「底色/纹理不匹配」补丁。
                 * 改为优先 LaMa 基于周围真实纹理重建；只有模型不可用/超时才回退调和。
                 */
                if (lamaFill(cur, wideMask, w, h, box, deadlineNanos, allLama)) {
                    methods.add("lama-textured");
                    or(all, wideMask);
                    or(textured, wideMask);
                    if (props.isVerbose()) log.info("[box] {} -> lama-textured (inner={} ring={})",
                            box, String.format("%.1f", innerStdEarly), String.format("%.1f", ringStdEarly));
                    continue;
                }
                if (harmonicFill(copy(cur), cur, wideMask, w, h, box, 40)) {
                    methods.add("harmonic-textured");
                    or(all, wideMask);
                    if (props.isVerbose()) log.info("[box] {} -> harmonic-textured (inner={} ring={})",
                            box, String.format("%.1f", innerStdEarly), String.format("%.1f", ringStdEarly));
                    continue;
                }
                if (fallbackAfterLamaTimeout(cur, px, wideMask, base, w, h, fbox)) {
                    methods.add("plane-timeout");
                    or(all, wideMask);
                    if (props.isVerbose()) log.info("[box] {} -> plane-timeout (纹理标题)", box);
                }
                continue;
            }
            if (!pillErase && box.height <= 160 && boxArea <= 120000 && cardFill(cur, px, w, h, box)) {
                methods.add("card");
                or(all, cardMask);
                if (props.isVerbose()) log.info("[box] {} -> card", box);
                continue;
            }
            boolean whitePanel = ringLum(px, mask, w, h) >= 185 && ringChroma(px, mask, w, h) < 18;
            if (whitePanel && !photo) {
                // 白面板上的深色字：只按字形擦，绝不做整框 flat 填充，避免把商品涂成白板
                if (!lamaFill(cur, mask, w, h, box, deadlineNanos, allLama)) {
                    if (fallbackAfterLamaTimeout(cur, px, mask, base, w, h, fbox)) {
                        methods.add("flat-timeout");
                        or(all, mask);
                        if (props.isVerbose()) log.info("[box] {} -> flat-timeout (白面板)", box);
                    }
                    continue;
                }
                methods.add("lama");
                or(all, mask);
                or(textured, mask);
                if (props.isVerbose()) log.info("[box] {} -> lama", box);
                continue;
            }
            /*
             * 白色商品面板保护：面板内接近方形的小框（礼盒/瓶身标签/产品缩略图）如果走 flat，
             * 会把整块商品涂成白板。这类框直接跳过擦除，宁可保留原文，也不破坏商品图。
             * 2026-11-29：只保护「近方形 + 笔画极少」的小框；细长的短文字标签照样擦除，
             * 否则大量小字标签会原样留在成图上（用户反馈的「擦除不干净」之一）。
             */
            int baseSeeds = count(base);
            /*
             * 第六批：比例阈值 1.5 → 1.25（「货号」这类两字标签 71×48=1.48 恰好被
             * 旧阈值拦下，整框跳过导致译文叠在原文上）；同时笔画种子密度要求
             * 1% → 2%，靠密度而不是形状区分「文字标签」与「产品小图」——
             * 真实产品图区域另有 PhotoRegionFilter 在 OCR 阶段兜底。
             */
            boolean textLikeSmall = box.width >= box.height * 1.25
                    && baseSeeds >= Math.max(12, (int) (boxArea * 0.02));
            if (box.width <= 150 && box.height <= 85 && boxArea <= 15000 && !textLikeSmall) {
                methods.add("skip-product-small");
                if (props.isVerbose()) log.info("[box] {} -> skip-product-small", box);
                continue;
            }
            if (box.width < box.height * 3.0 && boxArea <= 120000
                    && ringLum(px, mask, w, h) >= 185 && ringChroma(px, mask, w, h) < 18) {
                methods.add("skip-white-panel");
                if (props.isVerbose()) log.info("[box] {} -> skip-white-panel", box);
                continue;
            }
            /*
             * 大块光滑面板（详情页的玻璃面板/渐变底板上的整段说明文字）：
             * 面积超过 flat/harmonic 的原上限，旧路径交给 512 窗口滑动的 LaMa，
             * 窗口接缝会在面板上留下纵向条纹（森宝详情-15 实测）。
             * 只要「框内非笔画像素 + 环带」都足够平，就直接在整框上解 Laplace：
             * 结果只有大尺度明暗过渡，不可能复现字形，也没有窗口接缝。
             */
            double innerStd = innerNonStrokeStd(px, base, w, h, box);
            if (props.isVerbose() && boxArea >= 20000 && box.height >= 90) {
                log.info("[panel] {} innerStd={} ringStd={} photo={} inverted={}", box,
                        String.format("%.1f", innerStd),
                        String.format("%.1f", ringStd(px, mask, w, h)), photo, inverted);
            }
            if (!photo && !inverted && boxArea >= 20000 && boxArea <= 600000 && box.height >= 90
                    && innerStd < 16 && ringStd(px, mask, w, h) < 14
                    && harmonicFill(px, cur, mask, w, h, box, 40)) {
                methods.add("harmonic-panel");
                or(all, mask);
                if (props.isVerbose()) log.info("[box] {} -> harmonic-panel", box);
                continue;
            }
            if (!photo && !pillErase && box.height <= 160 && boxArea <= 120000
                    && box.width >= box.height * 3.0) {
                byte[] innerMask = new byte[w * h];
                if (innerFill(cur, px, innerMask, w, h, box)) {
                    mask = innerMask;
                    methods.add("flat-inner");
                    or(all, mask);
                    if (props.isVerbose()) log.info("[box] {} -> flat-inner", box);
                    continue;
                }
            }
            /*
             * 短而宽的中性行（柴犬主图-2「防撞缓冲」442×79）：字形掩膜只盖笔画，
             * 字底投影/黑边留在框内就是一圈空心影。整框交给 LaMa 重建，框已扩到投影外，
             * 墙面纹理由模型补，避免调和采样到相邻行。
             */

            double seedDensity = countInBox(base, w, box) / (double) Math.max(1, boxArea);
            /*
             * 紧框后的超大行（柴犬主图-4「立体设计」554×142）：整行背景是渐变墙，
             * LaMa 只重建字形会留下深色涂抹。这里改用整框调和：固定框外边界，内部按
             * Laplace 过渡，再轻模糊，得到连续墙面。只在宽高比≥3、面积够大的行启用。
             * 胖掩膜（seed>25%）不在此列，交给后面的整框调和，否则按列插值会出竖条。
             */
            if (!inverted && seedDensity <= 0.25 && box.width >= box.height * 2.8
                    && box.height <= 220 && boxArea >= 15000) {
                byte[] full = new byte[w * h];
                for (int y = box.y; y < box.y + box.height; y++)
                    for (int x = box.x; x < box.x + box.width; x++) full[y * w + x] = 1;
                if (boxArea >= 40000 && verticalExtendFill(cur, px, w, h, box)) {
                    blurBox(cur, w, h, box, 2);
                    methods.add("wide-extend");
                    or(all, full);
                    if (props.isVerbose()) log.info("[box] {} -> wide-extend", box);
                    continue;
                }
                if (boxArea >= 40000 && topExtendFill(cur, px, w, h, box)) {
                    blurBox(cur, w, h, box, 2);
                    methods.add("wide-top");
                    or(all, full);
                    if (props.isVerbose()) log.info("[box] {} -> wide-top", box);
                    continue;
                }
                if (boxArea >= 15000 && bottomExtendFill(cur, px, w, h, box)) {
                    blurBox(cur, w, h, box, 2);
                    methods.add("wide-bottom");
                    or(all, full);
                    if (props.isVerbose()) log.info("[box] {} -> wide-bottom", box);
                    continue;
                }
            }
            /*
             * 掩膜「过胖」保护：标题字压在窗影/亮条纹上时，距离判据会把整片窗光
             * 也算成笔画（柴犬主图-1「萌宠软胶/防撞垫」实测框内 seed 占 27%~60%）。
             * 这种胖掩膜交给 LaMa，模型会把大半个框涂成一块偏棕的平均色，
             * 还会漏掉少量白色笔画；交给 wide-extend 又会按列插值出竖条纹。
             * 此时改用整框调和：只依赖框外一圈真实像素，内部平滑过渡，
             * 至少保证边界没有亮度断层，也不会留下字形或竖条。
             *
             * photoMask=true 时墙面也会被判成实景，但环带 std<22 说明背景足够平，
             * 仍应走调和；真正的纹理照片环带 std 高，继续交给 LaMa 保纹理。
             */
            double heavyRingStd = ringStd(px, mask, w, h);
            double heavyInnerStd = innerNonStrokeStd(px, base, w, h, box);
            /*
             * 框内纹理保护：若框内非笔画区的明暗起伏明显强于框外环带
             * （innerStd >> ringStd），说明框内是「带结构线的底图」（科技六边形网格、
             * 斜线纹理），而非「光滑面板」。此时整框调和会把纹理抹成纯色矩形。
             * 交给 LaMa 基于周围纹理重建，虽可能留极淡字影，但保住原图结构。
             * 实测详情-1 主标题 innerStd=28.8 / ringStd=15.8（比值 1.8）应排除；
             * 纯色面板 innerStd 通常 <10，不受影响。
             */
            boolean texturedInner = heavyInnerStd > Math.max(16, heavyRingStd * 1.4);
            if (seedDensity > 0.25 && boxArea >= 15000 && boxArea <= 200000
                    && box.width >= box.height * 2.0 && box.height <= 220
                    && heavyRingStd < 22 && !texturedInner) {
                byte[] full = new byte[w * h];
                for (int y = box.y; y < box.y + box.height; y++)
                    for (int x = box.x; x < box.x + box.width; x++) full[y * w + x] = 1;
                if (harmonicFill(px, cur, full, w, h, box, 40)) {
                    methods.add("harmonic-heavy-mask");
                    or(all, full);
                    if (props.isVerbose()) log.info("[box] {} -> harmonic-heavy-mask", box);
                    continue;
                }
                if (bottomExtendFill(cur, px, w, h, box)) {
                    blurBox(cur, w, h, box, 2);
                    methods.add("wide-bottom");
                    or(all, full);
                    if (props.isVerbose()) log.info("[box] {} -> wide-bottom（胖掩膜兜底）", box);
                    continue;
                }
            }

            String method;
            /*
             * 暗底白字先试调和解：flat 会把渐变烟雾拉成一块均匀板，darkFieldFill 的
             * 平面/锚点也只能拉直，最终留下矩形；调和解只固定四周真实像素，内部按
             * Laplace 过渡，至少不会出现“左右两色”的直条。
             * 但彩色标签（橙底白字、红底白字）必须继续走 flat：它们的背景本来就是
             * 单色块，调和解会把标签颜色平均成灰。用环带饱和度 <35 区分中性暗底。
             */
            /*
             * 饱和外扩小框优先逐行插值（森宝详情-1 徽章行实测）：这类框外扩后
             * 是一大片高洞，压在「大气辉光/地球弧线」这类水平条带背景上——
             * 二维 Laplace 会把底部亮色雾化漫延进整个洞，manga-LaMa 会填平色，
             * 平面拟合会把辉光拉成线性渐变，全都会留痕。
             * 逐行取本行 wide 掩膜外两侧的真实像素做线性插值，背景的垂直
             * 结构逐行原样保留；行内左右端点色差过大（横向结构背景）则放弃。
             */
            if (saturated && rowInterpFill(cur, cur, wide, w, h, fbox,
                    dilatedRects.subList(boxIndex + 1, dilatedRects.size()))) {
                mask = wide;
                methods.add("row-interp");
                or(all, wide);
                or(textured, wide);
                if (props.isVerbose()) log.info("[box] {} -> row-interp（饱和外扩，逐行渐变）", box);
                continue;
            }
            boolean darkBg = ringLum(px, mask, w, h) < 120;
            double chroma = darkBg ? ringChroma(px, mask, w, h) : 255;
            /*
             * 饱和外扩的小框（徽章/图标行）环带常压到下方亮色大气层或上方亮瓷砖，
             * ringLum 被拉过 120，darkBg 判假，harmonic 被跳过后落到 manga-LaMa
             * 的大洞平色填充，盖掉前面框做好的渐变（森宝详情-1 徽章行实测）。
             * 这类框只要环带色度低（非彩色标签）就允许走调和：外扩掩膜大多被
             * 前一个框的渐变填充覆盖，调和以真实环带 + 已填充区域为边界，
             * 结果是连续的渐变而不是突兀的平色。
             */
            if (!photo && !inverted && box.height <= 120 && boxArea <= props.getMaxFlatArea()
                    && (darkBg && chroma < 35 || saturated && ringChroma(px, mask, w, h) < 60)
                    && harmonicFill(px, cur, mask, w, h, fbox)) {
                method = "harmonic";
                methods.add(method);
                or(all, mask);
                // 调和解是纯平滑解，不给它标记 textured 会在颗粒背景上显得「塑料」；
                // grain 按环带噪声强度自适配，平滑背景几乎不注入
                or(textured, mask);
                if (props.isVerbose()) log.info("[box] {} -> {}", box, method);
                continue;
            }
            if (!photo && !inverted && props.isPlateFillEnabled()
                    && box.height <= props.getPlateFillMaxHeight()
                    && boxArea <= props.getMaxFlatArea()
                    && plateFill(cur, px, wide, w, h, fbox)) {
                mask = wide;
                method = "plate";
            } else if (!photo && !inverted && box.height <= props.getFlatMaxHeight() && boxArea <= props.getMaxFlatArea()
                    && flatFill(cur, px, wide, base, w, h, fbox)) {
                mask = wide;
                method = "flat";
            } else if (!photo && !inverted && boxArea <= props.getMaxFlatArea()
                    && (box.height <= 60
                        /*
                         * 62–120px 的标签行（THEM/YOU 这类压在实心色条上的白字）也算矮行：
                         * 只要环带足够平（std<4.5）且是中性/深色（亮度<190），平面填充比
                         * harmonic+lama 更干净。亮色（黄胶囊）不在此列——放宽到 90px 曾让
                         * 详情-4 的胶囊右半段出现偏亮矩形，所以这里用「环带平坦度 + 亮度」双闸。
                         */
                        || (box.height <= 120 && ringStd(px, mask, w, h) < 4.5
                            && ringLum(px, mask, w, h) < 190))
                    && planeFillFromRing(cur, px, wide, w, h, fbox)) {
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
                double rough = boundaryRoughness(px, mask, w, h);
                /*
                 * 环带标准差小不代表「背景里没有结构」：标题横跨头发、窗纱折痕时，
                 * 环带统计上依然很平，但掩膜旁边就是高方差像素。纯调和会把那缕头发涂成一团雾，
                 * 所以再查一遍掩膜外侧的局部方差，粗糙像素占比高就不许走纯调和。
                 */
                if (!inverted && ring < 8.0 && boxArea <= props.getMaxFlatArea() && rough < 0.15
                        && harmonicFill(px, cur, mask, w, h, fbox)) {
                    method = "harmonic";
                    methods.add(method);
                    or(all, mask);
                    continue;
                }
                if (!lamaFill(cur, mask, w, h, box, deadlineNanos, allLama)) {
                    if (fallbackAfterLamaTimeout(cur, px, mask, base, w, h, fbox)) {
                        method = "flat-timeout";
                    } else {
                        continue;
                    }
                } else {
                    float[][][] lamaCopy = copy(cur);
                /*
                 * 软融合（调和解 × 羽化平滑度图 × LaMa）只对「小块 + 边界足够平坦」启用：
                 * 调和解本质是 Laplace 边界插值，在墙面/渐变底上能消除淡字影；但大块标题
                 * 压在照片/散景上时，插值解是一整片边界色，叠在照片上就是一块明显的浅色
                 * 雾斑（详情-1 标题右侧 300×120 灰白块、详情-5 天花板、详情-3 中部横条）。
                 * 这类框只保留 LaMa 重建 + harmonize 色调对齐，纹理交给模型。
                 */
                boolean blendable = !inverted
                        && boxArea <= props.getHarmonicBlendMaxArea()
                        && rough < props.getHarmonicBlendMaxRoughness();
                if (blendable && harmonicFill(px, cur, mask, w, h, fbox)) {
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
                }
            } else {
                if (!lamaFill(cur, mask, w, h, box, deadlineNanos, allLama)) {
                    if (fallbackAfterLamaTimeout(cur, px, mask, base, w, h, fbox)) {
                        method = "flat-timeout";
                    } else {
                        continue;
                    }
                } else {
                    method = "lama";
                }
            }
            if (method.contains("lama")) or(textured, mask);
            /*
             * 小图形（标题条/胶囊/徽章）擦完常比环带亮一截：白字外圈的辉光把填充色拉亮了。
             * 这里把「填充区内部的中位色」拉到「环带中位色」，只对矮框生效，
             * 照片类大框继续交给 harmonize，避免把人脸/头发整体压暗。
             */
            if (box.height <= 120 && !method.equals("lama") && !method.equals("flat-ring")
                    && !method.equals("flat-inner"))
                matchRingColor(px, cur, mask, w, h, fbox);
            // 大块雾（LaMa 在亮散景上重建的整片偏色）：低频局部场校正
            // 大块雾低频校正只对亮背景 LaMa 生效：暗底（环带亮度 < 120）LaMa 本身已能接住渐变，
            // 再按环带平均值平移会把笔画区压成一块可见的暗斑（迷你主图-5 标题实测）。
            if (boxArea >= 15000 && method.contains("lama") && ringLum(px, mask, w, h) >= 120)
                fogBalance(px, cur, mask, w, h, box);
            // 暗场低频替换：深底白字在 flat/flat-ring/lama 之后仍可能留亮痕，按环带场重写填充低频
            // 暗场低频替换只用于平面填充：LaMa / 调和本身带二维背景结构，再按“平面/左右锚点”
            // 重写会把烟雾、斜向光带拉成直条，反而留下矩形。见主图-5 标题实测。
            if (boxArea >= 4000 && (method.equals("flat") || method.equals("flat-ring")))
                darkFieldFill(px, cur, mask, all, w, h, fbox);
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
        if (maskOut != null && maskOut.length == w * h) {
            System.arraycopy(all, 0, maskOut, 0, w * h);
        }
        return toImage(cur, w, h);
    }

    private String methodLabel(String m) {
        return switch (m) {
            case "flat" -> "纯色块平面填充";
            case "flat-inner" -> "框内标签底色填充";
            case "harmonic" -> "光滑背景调和填充";
            case "bicolor" -> "双色块最近邻延伸";
            case "bar" -> "实色条内刷色";
            default -> "LaMa 原生窗口重建";
        };
    }

    // ==================================================== A. 纯色块

    /**
     * 环带主色簇足够纯时，用平面拟合填满掩膜，返回是否采用。
     *
     * @param strokeMask 未膨胀的笔画掩膜，用于采集框内字缝（同色块的可信主色锚点）
     */
    /**
     * P0-2：彩色实心板/胶囊标题条的横向插值填充。
     *
     * <p>从框左右各 20% 宽度的环带取中位色（避开掩膜），要求环带色度足够高、
     * 左右色差足够小，再按 x 方向线性插值，上下用 2px 羽化。
     * 目标是替换「深色渐变胶囊 + 白字」场景里 LaMa 抬亮 30~50 级的问题。</p>
     */
    private boolean plateFill(float[][][] cur, float[][][] src, byte[] mask,
                              int w, int h, Rectangle box) {
        if (ringChroma(src, mask, w, h) < props.getPlateFillMinChroma()) return false;
        int bandW = Math.max(8, Math.min(40, box.width / 5));
        List<float[]> left = new ArrayList<>();
        List<float[]> right = new ArrayList<>();
        addBand(left, new ArrayList<>(), src, mask, w, h,
                box.x - bandW, box.x, box.y, box.y + box.height, box);
        addBand(right, new ArrayList<>(), src, mask, w, h,
                box.x + box.width, box.x + box.width + bandW, box.y, box.y + box.height, box);
        if (left.size() < 24 || right.size() < 24) return false;
        float[] lc = median(left);
        float[] rc = median(right);
        double diff = Math.sqrt(sq(lc[0] - rc[0], lc[1] - rc[1], lc[2] - rc[2]));
        if (diff > props.getPlateFillMaxColorDiff()) return false;

        float[] alpha = feather(mask, w, h, 2.0);
        int x0 = Math.max(0, box.x), x1 = Math.min(w, box.x + box.width);
        int y0 = Math.max(0, box.y), y1 = Math.min(h, box.y + box.height);
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                float a = alpha[y * w + x];
                if (a <= 0) continue;
                double t = box.width <= 1 ? 0.5
                        : Math.max(0, Math.min(1, (x - box.x) / (double) box.width));
                for (int c = 0; c < 3; c++) {
                    float plate = (float) (lc[c] * (1 - t) + rc[c] * t);
                    cur[y][x][c] = cur[y][x][c] * (1 - a) + plate * a;
                }
            }
        }
        return true;
    }

    private boolean flatFill(float[][][] cur, float[][][] src, byte[] mask, byte[] strokeMask,
                             int w, int h, Rectangle box) {
        /*
         * 采样半径自适应（2026-11-27，柴犬防撞贴灰条实测）：
         * 固定 32px 对矮字框太大——27px 高的字压在 48px 高的浅灰色条上时，
         * 采样窗口会跨到框外的白底，主色簇取成白色，把灰条擦出一块白洞。
         * 改为随框高缩放：矮框只取紧贴字的一圈，保证采样落在同一色块内。
         */
        int pad = Math.max(10, Math.min(32, box.height / 2 + 6));
        int x0 = Math.max(0, box.x - pad), y0 = Math.max(0, box.y - pad);
        int x1 = Math.min(w, box.x + box.width + pad), y1 = Math.min(h, box.y + box.height + pad);

        List<float[]> cols = new ArrayList<>();
        List<float[]> coords = new ArrayList<>();
        /*
         * 字缝优先（2026-11-27 柴犬灰条实测）：文字框内未被掩膜覆盖的像素与笔画
         * 共享同一色块，是最可信的主色锚点。若只按 pad 窗口采样，浅灰条上的矮字
         * 会因为掩膜吃掉了条内像素而主要采到框外白底，把灰条擦成白洞。
         * 先把字缝采样进来，后续「距离中位 <22 的主色簇」自然会把框外异色滤掉。
         */
        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                if (strokeMask[y * w + x] != 0) continue;
                cols.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
                coords.add(new float[]{x, y});
            }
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

    /** 去掉长直线段：标签白描边、框内大块白墙会被亮度差误判为字，连续长度远大于笔画。 */
    private void removeLongRuns(byte[] mask, int w, int h, Rectangle box, int maxRun) {
        int x0 = Math.max(0, box.x - 8), x1 = Math.min(w, box.x + box.width + 8);
        int y0 = Math.max(0, box.y - 8), y1 = Math.min(h, box.y + box.height + 8);
        for (int y = y0; y < y1; y++) {
            int run = 0;
            for (int x = x0; x <= x1; x++) {
                boolean on = x < x1 && mask[y * w + x] != 0;
                if (on) run++;
                else {
                    if (run > maxRun)
                        for (int k = x - run; k < x; k++) mask[y * w + k] = 0;
                    run = 0;
                }
            }
        }
        for (int x = x0; x < x1; x++) {
            int run = 0;
            for (int y = y0; y <= y1; y++) {
                boolean on = y < y1 && mask[y * w + x] != 0;
                if (on) run++;
                else {
                    if (run > maxRun)
                        for (int k = y - run; k < y; k++) mask[k * w + x] = 0;
                    run = 0;
                }
            }
        }
    }

    /** 上一次 cardFill 实际填充的像素集合，供 erase 的主 mask 合并。 */
    private byte[] cardMask = new byte[0];

    /**
     * 彩色卡片填充：从 OCR 框边缘向内做颜色 flood fill，得到卡片边界；
     * 只把框内、且落在卡片区域（外扩 10px 以盖住文字笔画空洞）的像素替换成卡片中位色。
     * 不跨卡片边界，因此不会把卡片外的商品/背景涂掉。
     */
    private boolean cardFill(float[][][] cur, float[][][] src, int w, int h, Rectangle box) {
        int bx0 = Math.max(0, box.x), by0 = Math.max(0, box.y);
        int bx1 = Math.min(w, box.x + box.width), by1 = Math.min(h, box.y + box.height);
        long total = (long) (bx1 - bx0) * (by1 - by0);
        if (total < 300) return false;

        List<float[]> all = new ArrayList<>();
        for (int y = by0; y < by1; y++)
            for (int x = bx0; x < bx1; x++)
                all.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
        float[] med = median(all);
        float mx = Math.max(med[0], Math.max(med[1], med[2]));
        float mn = Math.min(med[0], Math.min(med[1], med[2]));
        if (mx - mn < 20) {
            if (props.isVerbose()) log.info("[card-skip] {} 中性底 chroma={}", box, (int) (mx - mn));
            return false; // 中性白/灰底不是彩色卡片
        }
        /*
         * 主色占比闸：真正「纯色卡片/半透明标签」的核心区，多数像素贴近中位色
         * （森宝详情-3 标签条实测 48%~50%）；而压在科技纹理/照片上的标题框，
         * 像素沿底纹散开，占比明显更低（实测 34.5%）。若没有这道闸，泛洪种子
         * 会把纹理背景也连成一片，cardFill 用中位色整框覆盖，抹掉原图纹理。
         *
         * 关键：必须只看框「中心区」。调用方传入的 box 已经过外扩（+6px），
         * 边缘带进了大量周围深色背景，把占比冲淡到 57%（与标签 59% 重叠），
         * 直接按整框统计会失效。裁掉四周 6px 后标题回到 34.5%、标签 48%~50%。
         */
        int inset = Math.min(6, Math.min(bx1 - bx0, by1 - by0) / 4);
        int cx0 = bx0 + inset, cx1 = bx1 - inset;
        int cy0 = by0 + inset, cy1 = by1 - inset;
        long coreTotal = (long) (cx1 - cx0) * (cy1 - cy0);
        // 中心区单独取中位色，与占比统计保持同一口径（整框中位色会被外扩边缘带偏）
        List<float[]> core = new ArrayList<>();
        for (int y = cy0; y < cy1; y++) {
            for (int x = cx0; x < cx1; x++) core.add(src[y][x]);
        }
        float[] coreMed = median(core);
        int closeToMed = 0;
        for (float[] c : core) {
            if (Math.sqrt(sq(c[0] - coreMed[0], c[1] - coreMed[1], c[2] - coreMed[2])) < 42) {
                closeToMed++;
            }
        }
        if (coreTotal > 0 && closeToMed < coreTotal * 0.42) {
            if (props.isVerbose())
                log.info("[card-skip] {} 主色占比不足 {}/{}", box, closeToMed, coreTotal);
            return false; // 纹理/照片背景，不是纯色卡片，交给 LaMa 保纹理
        }

        // 从框四边扫一圈，把与卡片中位色接近的像素作为种子
        byte[] region = new byte[w * h];
        java.util.ArrayDeque<int[]> queue = new java.util.ArrayDeque<>();
        for (int x = bx0; x < bx1; x++) {
            seedCard(src, region, queue, x, by0, w, h, med, bx0 - 12, by0 - 12, bx1 + 12, by1 + 12);
            seedCard(src, region, queue, x, by1 - 1, w, h, med, bx0 - 12, by0 - 12, bx1 + 12, by1 + 12);
        }
        for (int y = by0; y < by1; y++) {
            seedCard(src, region, queue, bx0, y, w, h, med, bx0 - 12, by0 - 12, bx1 + 12, by1 + 12);
            seedCard(src, region, queue, bx1 - 1, y, w, h, med, bx0 - 12, by0 - 12, bx1 + 12, by1 + 12);
        }
        while (!queue.isEmpty()) {
            int[] p = queue.poll();
            int[] nx = {p[0] - 1, p[0] + 1, p[0], p[0]};
            int[] ny = {p[1], p[1], p[1] - 1, p[1] + 1};
            for (int k = 0; k < 4; k++)
                seedCard(src, region, queue, nx[k], ny[k], w, h, med,
                        Math.max(0, bx0 - 40), Math.max(0, by0 - 40),
                        Math.min(w, bx1 + 40), Math.min(h, by1 + 40));
        }
        long regionCount = 0;
        for (int y = by0; y < by1; y++)
            for (int x = bx0; x < bx1; x++) if (region[y * w + x] != 0) regionCount++;
        /*
         * 门槛从 55% 放宽到 50%：橙色提示条这种「粗白字 + 橙色底」的框，
         * 文字本身能占掉 45% 以上，卡片色只剩 54%，差一点就被判成非卡片，
         * 转而走 wide-bottom 把整条橙带涂成墙色（柴犬主图-1 实测）。
         */
        if (regionCount < total * 0.5) {
            if (props.isVerbose())
                log.info("[card-skip] {} 卡片区域不足 {}/{}", box, regionCount, total);
            return false;
        }

        /*
         * 直接补「封闭空洞」而不是固定半径膨胀：48px 以上的粗标题笔画内部
         * 会留一整块白字（森宝「功能详解」实测残留率 0.51），而把膨胀半径
         * 加到 32px 又会让 3 万级区域的膨胀退化到上亿次循环。
         * 从框四边对非卡片像素做泛洪，进不去的就是被笔画围住的内部空洞，
         * 一次 O(w·h) 扫描即可填满任意粗的笔画，也不会漫出卡片边界。
         */
        byte[] fill = fillHoles(region, w, h, box);
        byte[] out = new byte[w * h];
        for (int y = by0; y < by1; y++)
            for (int x = bx0; x < bx1; x++) {
                if (fill[y * w + x] == 0) continue;
                out[y * w + x] = 1;
                for (int c = 0; c < 3; c++) cur[y][x][c] = med[c];
            }
        cardMask = out;
        return true;
    }

    /**
     * 框内被 {@code region} 围住的封闭空洞（文字笔画内部）。
     *
     * <p>从框的四边对「非 region 像素」做泛洪，泛洪进不去的像素就是被笔画
     * 包住的内部；把它并入填充集合即可一次盖掉任意粗的笔画，且不会填到
     * 卡片外或与边框连通的装饰线条。</p>
     */
    private byte[] fillHoles(byte[] region, int w, int h, Rectangle box) {
        int bx0 = Math.max(0, box.x), by0 = Math.max(0, box.y);
        int bx1 = Math.min(w, box.x + box.width), by1 = Math.min(h, box.y + box.height);
        byte[] fill = region.clone();
        if (bx1 - bx0 < 2 || by1 - by0 < 2) {
            return fill;
        }
        boolean[] outside = new boolean[w * h];
        int[] queue = new int[(bx1 - bx0) * (by1 - by0)];
        int tail = 0;
        for (int x = bx0; x < bx1; x++) {
            tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, x, by0);
            tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, x, by1 - 1);
        }
        for (int y = by0; y < by1; y++) {
            tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, bx0, y);
            tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, bx1 - 1, y);
        }
        int head = 0;
        while (head < tail) {
            int p = queue[head++];
            int x = p % w;
            int y = p / w;
            if (x > bx0) tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, x - 1, y);
            if (x + 1 < bx1) tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, x + 1, y);
            if (y > by0) tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, x, y - 1);
            if (y + 1 < by1) tail = seedHole(region, outside, queue, tail, w, bx0, by0, bx1, by1, x, y + 1);
        }
        for (int y = by0; y < by1; y++) {
            for (int x = bx0; x < bx1; x++) {
                int i = y * w + x;
                if (fill[i] == 0 && !outside[i]) {
                    fill[i] = 1;
                }
            }
        }
        return fill;
    }

    /** 泛洪入队：框内、非卡片、未访问的像素标记为「与框外连通」。 */
    private int seedHole(byte[] region, boolean[] outside, int[] queue, int tail,
                         int w, int x0, int y0, int x1, int y1, int x, int y) {
        if (x < x0 || x >= x1 || y < y0 || y >= y1) {
            return tail;
        }
        int i = y * w + x;
        if (region[i] != 0 || outside[i]) {
            return tail;
        }
        outside[i] = true;
        queue[tail] = i;
        return tail + 1;
    }

    private void seedCard(float[][][] src, byte[] region, java.util.ArrayDeque<int[]> queue,
                          int x, int y, int w, int h, float[] med, int x0, int y0, int x1, int y1) {
        if (x < x0 || x >= x1 || y < y0 || y >= y1) return;
        int i = y * w + x;
        if (region[i] != 0) return;
        float[] c = src[y][x];
        if (Math.sqrt(sq(c[0] - med[0], c[1] - med[1], c[2] - med[2])) > 42) return;
        region[i] = 1;
        queue.add(new int[]{x, y});
    }

    private double bandStd(float[][][] src, int w, int y, int x0, int x1) {
        double sum = 0, sum2 = 0;
        int n = 0;
        for (int x = x0; x < x1; x++) {
            double l = 0.299 * src[y][x][0] + 0.587 * src[y][x][1] + 0.114 * src[y][x][2];
            sum += l; sum2 += l * l; n++;
        }
        if (n == 0) return 0;
        double mean = sum / n;
        return Math.sqrt(Math.max(0, sum2 / n - mean * mean));
    }

    /**
     * 横向背景延展：每个 y 取框左右两侧各 5 列干净背景的中位色，按 x 线性插值。
     * 适合单行短标题，避免上下采样碰到相邻行文字。
     */
    private boolean horizontalExtendFill(float[][][] cur, float[][][] src, int w, int h, Rectangle box) {
        int xL = Math.max(0, box.x - 50);
        int xR = Math.min(w - 1, box.x + box.width + 50);
        if (xL >= box.x || xR < box.x + box.width) return false;
        for (int y = box.y; y < box.y + box.height; y++) {
            float[] left = medianCols(src, y, Math.max(0, xL - 6), Math.min(w - 1, xL + 6));
            float[] right = medianCols(src, y, Math.max(0, xR - 6), Math.min(w - 1, xR + 6));
            if (left == null || right == null) return false;
            for (int x = box.x; x < box.x + box.width; x++) {
                float t = (x - box.x + 1f) / (box.width + 1f);
                for (int c = 0; c < 3; c++)
                    cur[y][x][c] = left[c] * (1 - t) + right[c] * t;
            }
        }
        return true;
    }

    private float[] medianCols(float[][][] src, int y, int x0, int x1) {
        List<float[]> vals = new ArrayList<>();
        for (int x = x0; x <= x1; x++)
            vals.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
        return vals.isEmpty() ? null : median(vals);
    }

    /**
     * 饱和外扩小框的逐行插值填充：填充区是 fbox 矩形，每行从 wide 掩膜外侧
     * 沿行方向找干净像素取中位端点，行内线性插值。背景的垂直结构（辉光带、
     * 地平线、水平纹理）逐行原样保留，不会像二维调和那样把亮色雾化漫延。
     *
     * @param pending 后续待处理框的外扩矩形：端点搜索必须跳过这些区域，
     *                否则会采到相邻框尚未擦除的图形（森宝详情-1 瓷砖 4 实测）
     * @return 任一行找不到干净端点、或左右端点色差过大（背景有横向结构，
     *         行内插值会拉出横向条纹）时返回 false，由上层走调和/LaMa
     */
    private boolean rowInterpFill(float[][][] cur, float[][][] src, byte[] wide,
                                  int w, int h, Rectangle fbox, List<Rectangle> pending) {
        int x0 = Math.max(0, fbox.x), x1 = Math.min(w, fbox.x + fbox.width);
        int y0 = Math.max(0, fbox.y), y1 = Math.min(h, fbox.y + fbox.height);
        if (x1 - x0 < 8 || y1 - y0 < 8) return false;
        int span = 48;
        int rows = y1 - y0;
        float[][] lefts = new float[rows][];
        float[][] rights = new float[rows][];
        for (int y = y0; y < y1; y++) {
            lefts[y - y0] = cleanRowColor(src, wide, w, y, x0 - 1, -1, span, pending);
            rights[y - y0] = cleanRowColor(src, wide, w, y, x1, 1, span, pending);
            if (lefts[y - y0] == null || rights[y - y0] == null) {
                if (props.isVerbose()) log.info("[row-interp] {} y={} 端点缺失 left={} right={}",
                        fbox, y, lefts[y - y0] == null, rights[y - y0] == null);
                return false;
            }
        }
        /*
         * 门禁（森宝详情-1 徽章带实测左右端点色差可达 91~135——这类背景
         * 本身带平滑水平渐变甚至水平结构带（大气辉光），逐行插值每行取
         * 自己的端点，垂直结构天然保留，行间跳变不是拒绝信号）：
         * 只拦「端点落在图形/文字上」的行——背景对图形的色差在 200+，
         * 而 legit 渐变背景 ≤140，取 170 为上限。
         */
        for (int r = 0; r < rows; r++) {
            if (colorDist(lefts[r], rights[r]) > 170) {
                if (props.isVerbose()) log.info("[row-interp] {} r={} 端点色差过大（疑似图形）", fbox, r);
                return false;
            }
        }
        float[] alpha = feather(wide, w, h, 1.5);
        for (int y = y0; y < y1; y++) {
            float[] left = lefts[y - y0];
            float[] right = rights[y - y0];
            for (int x = x0; x < x1; x++) {
                float a = alpha[y * w + x];
                if (a <= 0) continue;
                float t = x1 - x0 <= 1 ? 0.5f : (x - x0) / (float) (x1 - 1 - x0);
                for (int c = 0; c < 3; c++) {
                    float row = left[c] * (1 - t) + right[c] * t;
                    cur[y][x][c] = cur[y][x][c] * (1 - a) + row * a;
                }
            }
        }
        return true;
    }

    /**
     * 从 (xStart,y) 沿 dir 收集干净像素（wide==0 且不在 pending 外扩矩形内），
     * 最多 span 步、取前 6 个的中位色。
     */
    private float[] cleanRowColor(float[][][] src, byte[] wide, int w, int y,
                                  int xStart, int dir, int span, List<Rectangle> pending) {
        List<float[]> vals = new ArrayList<>();
        for (int step = 0; step < span; step++) {
            int x = xStart + dir * step;
            if (x < 0 || x >= w) break;
            if (wide[y * w + x] != 0) continue;
            boolean inPending = false;
            for (Rectangle p : pending) {
                if (p.contains(x, y)) {
                    inPending = true;
                    break;
                }
            }
            if (inPending) continue;
            vals.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
            if (vals.size() >= 6) break;
        }
        return vals.isEmpty() ? null : median(vals);
    }

    /**
     * 下侧背景延展：框上方紧挨上一行文字、纵向插值不可用时，取框下方干净背景的
     * 中位色填满整框。用于第二行标题，框已下扩到字形投影之外。
     */
    private boolean bottomExtendFill(float[][][] cur, float[][][] src, int w, int h, Rectangle box) {
        int yBot = Math.min(h - 1, box.y + box.height + 16);
        if (yBot < box.y + box.height) return false;
        if (bandStd(src, w, yBot, box.x, box.x + box.width) > 55) return false;
        for (int x = box.x; x < box.x + box.width; x++) {
            float[] bot = medianRows(src, x, Math.max(0, yBot - 5), Math.min(h - 1, yBot + 5));
            if (bot == null) return false;
            for (int y = box.y; y < box.y + box.height; y++)
                for (int c = 0; c < 3; c++) cur[y][x][c] = bot[c];
        }
        return true;
    }

    /**
     * 上侧背景延展：当框下方紧挨下一行文字、纵向插值不可用时，取框上方干净背景填框。
     *
     * <p>2026-11-28 修复：旧实现取一行中位色<b>整列同色</b>填满，压在蓝天/渐变墙上的
     * 大标题会形成边界清晰的矩形补丁（森宝主图-1「拼搭 MINI 基地整备场景」722×84，
     * 天空是自上而下的渐变，取顶部一行填 84px 高就成了一块浅蓝板）。现在改为
     * <b>按上方采样带的垂直斜率外推</b>：分别取两条相邻采样行，算出每列 RGB 的
     * y 方向变化率，沿该斜率延伸到框内每一行，渐变得以连续。</p>
     *
     * <p>斜率做钳制（单像素变化不超过 1.5 级），防止采样带碰到细线/高光时
     * 把颜色外推过头；墙面近似单色时斜率≈0，行为与旧版一致。</p>
     */
    private boolean topExtendFill(float[][][] cur, float[][][] src, int w, int h, Rectangle box) {
        int yTop = Math.max(0, box.y - 16);
        if (yTop >= box.y) return false;
        if (bandStd(src, w, yTop, box.x, box.x + box.width) > 55) return false;
        // 渐变闸（2026-11-28）：wide-top 原本假设「墙面近似单色」，取一行中位色填整框。
        // 若框顶上下采样带的亮度有明显梯度，说明背景是蓝天/渐变墙，单色填充会形成
        // 边界清晰的矩形补丁（森宝主图-1）。这种情形直接放弃，交给后续 LaMa/harmonic。
        int yFarCheck = Math.max(0, yTop - 12);
        if (yFarCheck < yTop) {
            double nearLum = 0, farLum = 0;
            int n = 0;
            for (int x = box.x; x < Math.min(w, box.x + box.width); x += 3) {
                float[] a = medianRows(src, x, Math.max(0, yTop - 2), Math.min(h - 1, yTop + 2));
                float[] b = medianRows(src, x, Math.max(0, yFarCheck - 2), Math.min(h - 1, yFarCheck + 2));
                if (a == null || b == null) continue;
                nearLum += 0.299 * a[0] + 0.587 * a[1] + 0.114 * a[2];
                farLum += 0.299 * b[0] + 0.587 * b[1] + 0.114 * b[2];
                n++;
            }
            // 12px 内亮度变化超过 6 级 = 明显渐变，单色填充会露馅
            if (n > 0 && Math.abs(nearLum - farLum) / n > 6) return false;
        }
        // 通过渐变闸的背景近似单色，按列取中位色填整框（与修复前一致的稳定行为）
        for (int x = box.x; x < box.x + box.width; x++) {
            float[] top = medianRows(src, x, Math.max(0, yTop - 5), Math.min(h - 1, yTop + 5));
            if (top == null) return false;
            for (int y = box.y; y < box.y + box.height; y++)
                for (int c = 0; c < 3; c++) cur[y][x][c] = top[c];
        }
        return true;
    }

    /**
     * 整行背景延展：取框上方/下方各 5 行干净背景的中位色，按 y 线性插值填满整框。
     * 适合横跨渐变墙的长标题；不会像 LaMa 那样在字形位置留下深色涂抹。
     */
    private boolean verticalExtendFill(float[][][] cur, float[][][] src, int w, int h, Rectangle box) {
        int yTop = Math.max(0, box.y - 16);
        int yBot = Math.min(h - 1, box.y + box.height + 16);
        if (yTop >= box.y || yBot < box.y + box.height) return false;
        // 采样带本身要是干净背景；框下方紧挨下一行文字时（柴犬-2 两行标题）直接放弃
        if (bandStd(src, w, yTop, box.x, box.x + box.width) > 55
                || bandStd(src, w, yBot, box.x, box.x + box.width) > 55) return false;
        int y1 = box.y, y2 = box.y + box.height - 1;
        for (int x = box.x; x < box.x + box.width; x++) {
            float[] top = medianRows(src, x, Math.max(0, yTop - 4), Math.min(h - 1, yTop + 4));
            float[] bot = medianRows(src, x, Math.max(0, yBot - 4), Math.min(h - 1, yBot + 4));
            if (top == null || bot == null) return false;
            for (int y = y1; y <= y2; y++) {
                float t = (y - y1 + 1f) / (y2 - y1 + 2f);
                for (int c = 0; c < 3; c++)
                    cur[y][x][c] = top[c] * (1 - t) + bot[c] * t;
            }
        }
        return true;
    }

    private float[] medianRows(float[][][] src, int x, int y0, int y1) {
        List<float[]> vals = new ArrayList<>();
        for (int y = y0; y <= y1; y++)
            vals.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
        return vals.isEmpty() ? null : median(vals);
    }

    /** 框内轻模糊：小框标签/短行填完后仍可能有 1px 抗锯齿描边，轻模糊收掉字影。 */
    private void blurBox(float[][][] cur, int w, int h, Rectangle box, int radius) {
        int x0 = Math.max(0, box.x), y0 = Math.max(0, box.y);
        int x1 = Math.min(w, box.x + box.width), y1 = Math.min(h, box.y + box.height);
        float[][][] copy = copy(cur);
        for (int y = y0; y < y1; y++)
            for (int x = x0; x < x1; x++) {
                float[] sum = new float[3];
                int n = 0;
                for (int dy = -radius; dy <= radius; dy++) {
                    int yy = y + dy;
                    if (yy < y0 || yy >= y1) continue;
                    for (int dx = -radius; dx <= radius; dx++) {
                        int xx = x + dx;
                        if (xx < x0 || xx >= x1) continue;
                        sum[0] += copy[yy][xx][0]; sum[1] += copy[yy][xx][1]; sum[2] += copy[yy][xx][2];
                        n++;
                    }
                }
                for (int c = 0; c < 3; c++) cur[y][x][c] = sum[c] / n;
            }
    }

    /**
     * 框内单色块填充：不依赖笔画掩膜（白字压在标签上时暗像素判据会把整块标签选进来），
     * 直接以框内中位色为底色，按亮度差找文字像素并填成底色。
     */
    private boolean innerFill(float[][][] cur, float[][][] src, byte[] resultMask,
                              int w, int h, Rectangle box) {
        int bx0 = Math.max(0, box.x), by0 = Math.max(0, box.y);
        int bx1 = Math.min(w, box.x + box.width), by1 = Math.min(h, box.y + box.height);
        long total = (long) (bx1 - bx0) * (by1 - by0);
        if (total < 200) return false;
        List<float[]> all = new ArrayList<>();
        for (int y = by0; y < by1; y++)
            for (int x = bx0; x < bx1; x++)
                all.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
        float[] med = median(all);
        double medLum = 0.299 * med[0] + 0.587 * med[1] + 0.114 * med[2];
        /*
         * 框内主色占比不足 55% 时不是单色卡片/墙面，而是商品图或照片：
         * 整框填充会把产品涂成一块白/色板（氛围棒右下的礼盒图、迷你机身细节都被这样擦坏过）。
         * 这类框退回 LaMa/字形路径，不整框填。
         */
        long close = 0;
        for (float[] c : all) {
            if (Math.sqrt(sq(c[0] - med[0], c[1] - med[1], c[2] - med[2])) < 30) close++;
        }
        if (close < total * 0.55) return false;

        byte[] text = new byte[w * h];
        for (int y = by0; y < by1; y++)
            for (int x = bx0; x < bx1; x++) text[y * w + x] = 1;
        clipToBox(text, w, h, box, 1);
        if (count(text) < total * 0.5) return false;

        if (!harmonicFill(src, cur, text, w, h, box, 12)) return false;
        blurBox(cur, w, h, box, 3);
        System.arraycopy(text, 0, resultMask, 0, w * h);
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
    /**
     * 暗场回填（深色底白字，只用于 flat / flat-ring）：平面填充在近黑渐变上会留下
     * +40~70 级的矩形亮雾（无人机主图左上标题、详情-5 顶部三行）。
     *
     * <p>LaMa / 调和结果本身已经带二维背景结构，再按平面或左右锚点重写会把烟雾、
     * 斜向光带拉直，反而产生矩形；因此这两种 method 不再进入本方法。</p>
     *
     * <p>做法：用掩膜外 30–160px 自适应环带做平面拟合得到框内的大尺度背景场，直接写进掩膜
     * （只在外沿 2–3px 与真实像素羽化衔接），再把环带的高频残差（src − blur3(src)）
     * 按框中心镜像搬进来，保住颗粒感——暗底上人眼对纹理不连续比亮度差更敏感。</p>
     *
     * <p>多道闸：环带亮度 &lt; 120、笔画 p85 亮度 − 环带亮度 &gt; 80（暗底亮字）、
     * 框内字缝与环带亮度差 &lt; 45（同一块背景）。橙色提示条、产品 logo 因此跳过，
     * 继续走原来的 flat / flat-ring / LaMa。</p>
     */
    private boolean darkFieldFill(float[][][] src, float[][][] cur, byte[] mask, byte[] all, int w, int h, Rectangle box) {
        double lum = ringLum(src, mask, w, h);
        /*
         * 不用环带标准差做闸：这批图（深底 + 细颗粒噪点 + 缓渐变）标准差常在 20 以上，
         * 但背景本身没有任何结构，正是最该做低频替换的场景。真正的安全闸放在逐像素处
         * ——只重写「原图明显是亮笔画」的像素，底色与产品像素一律不动。
         */
        if (lum > 120) return false;

        List<Float> strokes = new ArrayList<>();
        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                strokes.add(0.299f * src[y][x][0] + 0.587f * src[y][x][1] + 0.114f * src[y][x][2]);
            }
        if (strokes.size() < 200) return false;
        strokes.sort(Float::compare);
        /*
         * 用 85 分位而不是中位：稀疏大字（MINI 无人机）的掩膜被膨胀环占掉大半，
         * 中位亮度会落回背景色，中位判据会把整批白字框判成「没有亮笔画」。
         * 85 分位稳定落在笔画本体上，同时仍能挡住「深底深字」这类不该改的框。
         */
        double strokeLum = strokes.get((int) (strokes.size() * 0.85));
        if (strokeLum - lum < 80) {
            if (props.isVerbose())
                log.info("[dark-skip] {} 非亮字框 lum={} 笔画p85={}", box, (int) lum, (int) strokeLum);
            return false;
        }

        /*
         * 字缝一致性闸：框里没被掩膜盖住的像素（字缝）与框外环带必须属于同一块背景。
         * 橙色圆角条上的白字，字缝是橙、环带是暗底，两者差 100 级以上；
         * 这种框已经被 flat/flat-ring 正确填成橙色，再来一次「按环带低频重写」只会把
         * 整条橙带染成脏棕（实测详情-5 底部提示条）。差 > 45 一律跳过。
         */
        List<Float> gapLums = new ArrayList<>();
        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                int i = y * w + x;
                if (mask[i] != 0) continue;
                gapLums.add(0.299f * src[y][x][0] + 0.587f * src[y][x][1] + 0.114f * src[y][x][2]);
            }
        if (gapLums.size() >= 200) {
            gapLums.sort(Float::compare);
            double gapLum = gapLums.get(gapLums.size() / 2);
            if (Math.abs(gapLum - lum) > 45) {
                if (props.isVerbose())
                    log.info("[dark-skip] {} 框内外不同色 lum={} 字缝={}", box, (int) lum, (int) gapLum);
                return false;
            }
        }

        int x0 = 0, y0 = 0, x1 = 0, y1 = 0, ringCnt = 0;        for (int pad : new int[]{20, 60, 100}) {
            x0 = Math.max(0, box.x - pad);
            y0 = Math.max(0, box.y - pad);
            x1 = Math.min(w, box.x + box.width + pad);
            y1 = Math.min(h, box.y + box.height + pad);
            ringCnt = 0;
            for (int y = y0; y < y1; y++)
                for (int x = x0; x < x1; x++) {
                    int i = y * w + x;
                    if (mask[i] != 0 || all[i] != 0) continue;
                    float l = 0.299f * src[y][x][0] + 0.587f * src[y][x][1] + 0.114f * src[y][x][2];
                    if (l > lum + 45) continue;
                    ringCnt++;
                }
            if (ringCnt >= 120) break;
        }
        if (ringCnt < 120) return false;

        /*
         * 暗场回填只修「平面填充」留下的矩形亮雾；LaMa / 调和本身带二维背景结构，
         * 再用平面或左右锚点重写会把烟雾、斜向光带拉直，反而产生矩形。
         * 见迷你无人机主图-5：标题走 lama，原逻辑回填后留下一条灰板；
         * 跳过回填后 LaMa 的渐变与周围连续。
         */

        /*
         * Poisson 打底（seamless）：直接调和解只保证边界匹配，内部会被拉成均匀面，
         * 暗底的大尺度斜向光带整块消失，近看是一块矩形「塑料板」（详情-5 实测：
         * 框外左 65、右 33，擦完框内左中右全是 45）。
         * 这里改解 ∇²u = ∇²f，f 取环带的平面拟合：暗底背景在框尺度内基本是线性渐变，
         * 平面既是低噪声估计、又能跟着斜向光带走；边界仍是真实像素，矩形痕迹无从产生。
         * 采样窗口自适应外扩：膨胀后的掩膜经常把框±26 占满，只有几条边能采到样本。
         */
        int gx0 = Math.max(0, box.x - 26), gy0 = Math.max(0, box.y - 26);
        int gx1 = Math.min(w, box.x + box.width + 26), gy1 = Math.min(h, box.y + box.height + 26);
        int gw = gx1 - gx0, gh = gy1 - gy0;
        float[] xs = null, ys = null;
        float[][] vals = null;
        /*
         * 采样只取框外 45px 的窄环：暗底的斜向光带在 100px 外就开始换向，
         * 用 ±160px 的宽窗拟合会把远处的相反梯度平均进来，斜率被削平（实测左端 51 而非 65）。
         */
        {
            List<Float> lx = new ArrayList<>();
            List<Float> ly = new ArrayList<>();
            List<float[]> lv = new ArrayList<>();
            /*
             * 自适应采样带：薄行框（38px 高的 Special rolling）膨胀后 45px 内全是掩膜，
             * 采不到样本就会整框跳过、留下原来的亮块；逐级外扩到 160px 才够。
             */
            for (int pad : new int[]{30, 60, 100, 160}) {
                int sx0 = Math.max(0, box.x - pad), sy0 = Math.max(0, box.y - pad);
                int sx1 = Math.min(w, box.x + box.width + pad), sy1 = Math.min(h, box.y + box.height + pad);
                lx.clear();
                ly.clear();
                lv.clear();
                for (int y = sy0; y < sy1; y += 2)
                    for (int x = sx0; x < sx1; x += 2) {
                        int i = y * w + x;
                        if (mask[i] != 0 || all[i] != 0) continue;
                        float l = 0.299f * src[y][x][0] + 0.587f * src[y][x][1] + 0.114f * src[y][x][2];
                        if (l > lum + 45) continue;
                        lx.add((float) x);
                        ly.add((float) y);
                        lv.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
                    }
                if (lx.size() >= 120) break;
            }
            if (lx.size() >= 120) {
                xs = new float[lx.size()];
                ys = new float[ly.size()];
                for (int k = 0; k < xs.length; k++) { xs[k] = lx.get(k); ys[k] = ly.get(k); }
                vals = lv.toArray(new float[0][]);
            }
        }
        if (xs == null) {
            if (props.isVerbose()) log.info("[dark-skip] {} 环带样本不足", box);
            return false;
        }
        double[] coef = planeFit(xs, ys, vals);
        float[][][] fld = new float[gh][gw][3];
        for (int y = 0; y < gh; y++) {
            double yy = (gy0 + y) / 100.0;
            for (int x = 0; x < gw; x++) {
                double xx = (gx0 + x) / 100.0;
                for (int c = 0; c < 3; c++)
                    fld[y][x][c] = (float) (coef[c * 3] * xx + coef[c * 3 + 1] * yy + coef[c * 3 + 2]);
            }
        }

        /*
         * 左右锚点线性：平面的斜率是「全部环带样本的最小二乘」，框横跨大跨度光带时
         * （详情-5 标题条 529px 宽，左缘 65、右缘 33）会被平均成中间值 45，
         * 两端各差十几级，肉眼仍是一块「暗板」。改用紧贴框左右两侧的竖直锚带逐行取色，
         * 框内按 x 线性插值——两端必然贴住真实像素，中间顺着斜向光带走。
         * 锚带样本不足、或左右几乎同色（纯黑底 / 小框）时保留平面拟合。
         */
        if (box.width >= 180 && box.height >= 24) {
            int bw = box.width, bh = box.height;
            float[][] lc = new float[bh][3], rc = new float[bh][3];
            boolean[] ok = new boolean[bh];
            float lm = 0, rm = 0;
            int rows = 0;
            for (int row = 0; row < bh; row++) {
                int y = box.y + row;
                if (y < 0 || y >= h) continue;
                int cl = 0, cr = 0;
                for (int d = 8; d <= 36; d++) {
                    int xl = box.x - d;
                    if (xl >= 0) {
                        int i = y * w + xl;
                        float l = 0.299f * src[y][xl][0] + 0.587f * src[y][xl][1] + 0.114f * src[y][xl][2];
                        if (all[i] == 0 && l <= lum + 45) {
                            for (int c = 0; c < 3; c++) lc[row][c] += src[y][xl][c];
                            cl++;
                        }
                    }
                    int xr = box.x + bw + d;
                    if (xr < w) {
                        int i = y * w + xr;
                        float l = 0.299f * src[y][xr][0] + 0.587f * src[y][xr][1] + 0.114f * src[y][xr][2];
                        if (all[i] == 0 && l <= lum + 45) {
                            for (int c = 0; c < 3; c++) rc[row][c] += src[y][xr][c];
                            cr++;
                        }
                    }
                }
                if (cl >= 8 && cr >= 8) {
                    for (int c = 0; c < 3; c++) {
                        lc[row][c] /= cl;
                        rc[row][c] /= cr;
                    }
                    lm += 0.299f * lc[row][0] + 0.587f * lc[row][1] + 0.114f * lc[row][2];
                    rm += 0.299f * rc[row][0] + 0.587f * rc[row][1] + 0.114f * rc[row][2];
                    ok[row] = true;
                    rows++;
                }
            }
            // 断行用同方向的相邻有效行补齐，避免插值出现横向条带
            for (int row = 1; row < bh; row++)
                if (!ok[row] && ok[row - 1]) {
                    for (int c = 0; c < 3; c++) { lc[row][c] = lc[row - 1][c]; rc[row][c] = rc[row - 1][c]; }
                    ok[row] = true;
                }
            for (int row = bh - 2; row >= 0; row--)
                if (!ok[row] && ok[row + 1]) {
                    for (int c = 0; c < 3; c++) { lc[row][c] = lc[row + 1][c]; rc[row][c] = rc[row + 1][c]; }
                    ok[row] = true;
                }
            boolean useAnchor = rows >= Math.max(6, bh / 2) && Math.abs(lm - rm) / rows > 12.0;
            if (useAnchor) {
                for (int gy = 0; gy < gh; gy++) {
                    int row = Math.min(bh - 1, Math.max(0, (gy0 + gy) - box.y));
                    for (int gx = 0; gx < gw; gx++) {
                        float t = bw > 1 ? (float) ((gx0 + gx) - box.x) / (bw - 1) : 0f;
                        t = Math.max(0f, Math.min(1f, t));
                        for (int c = 0; c < 3; c++)
                            fld[gy][gx][c] = lc[row][c] * (1 - t) + rc[row][c] * t;
                    }
                }
                if (props.isVerbose())
                    log.info("[dark-anchor] {} 左={} 右={} 行数={}", box,
                            (int) (lm / rows), (int) (rm / rows), rows);
            }
        }

        /*
         * 直接用平面拟合填，只在掩膜最外 2~3px 与真实像素羽化衔接。
         * 之前试过完整 Poisson 迭代（∇²u = ∇²f）：边界连续但内部被边界带拉低 14 级
         * （实测框内左端 51 / 框外 65），矩形反而更明显。平面本身已经贴着斜向光带，
         * 一点羽化就够盖住接缝。
         */
        float[][][] u = copy(cur);
        float[] edge = feather(mask, w, h, 5.0);
        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                int ly = y - gy0, lx = x - gx0;
                float a = Math.min(1f, edge[i] * 1.5f);
                for (int c = 0; c < 3; c++) {
                    u[y][x][c] = cur[y][x][c] * (1 - a) + fld[ly][lx][c] * a;
                }
            }

        float[][] curW = new float[h][w];
        float[][][] curC = new float[h][w][3];
        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                curW[y][x] = 1f;
                for (int c = 0; c < 3; c++) curC[y][x][c] = cur[y][x][c];
            }
        curW = boxBlur3(curW, 12.0);
        curC = gaussian(curC, w, h, 12.0);

        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                float cw = curW[y][x];
                for (int c = 0; c < 3; c++) {
                    float low = cw > 1e-3f ? curC[y][x][c] / cw : cur[y][x][c];
                    /*
                     * 高频只留 0.10：暗底没有纹理可保，留多了等于把 LaMa 的字形残留又贴回填充区。
                     */
                    float detail = Math.max(-10f, Math.min(10f, cur[y][x][c] - low));
                    cur[y][x][c] = u[y][x][c] + detail * 0.10f;
                }
            }
        /*
         * 纹理回填：调和解在数值上与四周一致（实测框内 45、框上 44、框下 46），
         * 但原图暗底有细颗粒与斜向光带的高频，填充区被平滑后就成了「塑料块」——
         * 人眼对纹理不连续比亮度差更敏感。这里以框中心做镜像，把框外未被文字占用的
         * 像素的高频残差（src − blur3(src)）搬进掩膜内，亮度不变、颗粒感回来。
         */
        float[][][] blurred = gaussian(src, w, h, 3.0);
        double bcx = box.x + box.width / 2.0, bcy = box.y + box.height / 2.0;
        /*
         * 残差先归零再搬：镜像点常落在偏暗的一侧，直接叠加会让整块再压暗 6–8 级
         * （详情-5 锚点给 56，写完只剩 48，边界反而更明显）。
         */
        double rsum = 0, rcnt = 0;
        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                int mx = (int) (2 * bcx - x), my = (int) (2 * bcy - y);
                if (mx < 1 || mx >= w - 1 || my < 1 || my >= h - 1) continue;
                if (mask[my * w + mx] != 0) continue;
                float l = 0.299f * src[my][mx][0] + 0.587f * src[my][mx][1] + 0.114f * src[my][mx][2];
                if (l > lum + 45) continue;
                for (int c = 0; c < 3; c++) rsum += src[my][mx][c] - blurred[my][mx][c];
                rcnt += 3;
            }
        float bias = rcnt > 0 ? (float) (rsum / rcnt) : 0f;
        for (int y = Math.max(0, box.y); y < Math.min(h, box.y + box.height); y++)
            for (int x = Math.max(0, box.x); x < Math.min(w, box.x + box.width); x++) {
                int i = y * w + x;
                if (mask[i] == 0) continue;
                int mx = (int) (2 * bcx - x), my = (int) (2 * bcy - y);
                if (mx < 1 || mx >= w - 1 || my < 1 || my >= h - 1) continue;
                if (mask[my * w + mx] != 0) continue;
                float l = 0.299f * src[my][mx][0] + 0.587f * src[my][mx][1] + 0.114f * src[my][mx][2];
                if (l > lum + 45) continue;
                for (int c = 0; c < 3; c++) {
                    cur[y][x][c] = clamp(cur[y][x][c] + (src[my][mx][c] - blurred[my][mx][c]) - bias);
                }
            }
        if (props.isVerbose())
            log.info("[dark] {} 环带亮度={} 笔画亮度={} 已做调和解回填",
                    box, (int) lum, (int) strokeLum);
        return true;
    }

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

    /**
     * 框内「非笔画像素」的标准差（三通道平均）。
     *
     * <p>用来判断文字底下的背景本身是否光滑：数值小说明是面板/底板，
     * 调和解可以安全地铺满整框；数值大说明压着照片/纹理，必须交给 LaMa。</p>
     */
    private double innerNonStrokeStd(float[][][] src, byte[] stroke, int w, int h, Rectangle box) {
        int x0 = Math.max(0, box.x), y0 = Math.max(0, box.y);
        int x1 = Math.min(w, box.x + box.width), y1 = Math.min(h, box.y + box.height);
        int step = Math.max(1, Math.min(x1 - x0, y1 - y0) / 48);
        double total = 0;
        int samples = 0;
        for (int y = y0; y < y1; y += step) {
            for (int x = x0; x < x1; x += step) {
                if (stroke[y * w + x] != 0) continue;
                samples++;
            }
        }
        if (samples < 60) return 999;
        for (int c = 0; c < 3; c++) {
            double sum = 0;
            double sumSq = 0;
            int count = 0;
            for (int y = y0; y < y1; y += step) {
                for (int x = x0; x < x1; x += step) {
                    if (stroke[y * w + x] != 0) continue;
                    double v = src[y][x][c];
                    sum += v;
                    sumSq += v * v;
                    count++;
                }
            }
            double mean = sum / count;
            total += Math.sqrt(Math.max(0, sumSq / count - mean * mean));
        }
        return total / 3.0;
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

    /** 掩膜外侧环带的中位色饱和度（max-min），用于区分「彩色标签」和「中性暗底烟雾」。 */
    private double ringChroma(float[][][] src, byte[] mask, int w, int h) {
        List<float[]> cols = new ArrayList<>();
        for (int y = 2; y < h - 2; y++)
            for (int x = 2; x < w - 2; x++) {
                if (mask[y * w + x] != 0) continue;
                if (!nearMask(mask, w, h, x, y, 18)) continue;
                cols.add(new float[]{src[y][x][0], src[y][x][1], src[y][x][2]});
            }
        if (cols.size() < 200) return 255;
        float[] med = median(cols);
        float max = Math.max(med[0], Math.max(med[1], med[2]));
        float min = Math.min(med[0], Math.min(med[1], med[2]));
        return max - min;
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
        return harmonicFill(src, cur, mask, w, h, box, 26);
    }

    private boolean harmonicFill(float[][][] src, float[][][] cur, byte[] mask, int w, int h,
                                 Rectangle box, int grow) {
        int x0 = Math.max(0, box.x - grow), y0 = Math.max(0, box.y - grow);
        int x1 = Math.min(w, box.x + box.width + grow), y1 = Math.min(h, box.y + box.height + grow);
        // 只要窗口四周还留有未掩膜的真实像素就有边界条件；整窗恰好等于整图也可以解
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
        /*
         * 暗底场景的边界去白字：grow 窗口会跨到相邻文字行，若把窗口边界上的白字
         * （亮度远高于暗底中位色）当已知像素参与归一化卷积，调和结果会被拉成浅灰
         * 雾团（详情-9 人仔卡片实测：原深蓝 (42,52,62) 被填成 (95~124,102~130)）。
         * 仅在窗口已知像素的中位亮度 <120（暗底）时剔除明显偏亮的离群像素；
         * 白底场景（中位亮度 ≥120）保持不变，避免误伤白面板上的深色字。
         */
        java.util.List<Float> knownLum = new java.util.ArrayList<>();
        for (int y = 0; y < rh; y++)
            for (int x = 0; x < rw; x++) {
                if (mask[(y0 + y) * w + x0 + x] != 0) continue;
                float[] c = cur[y0 + y][x0 + x];
                knownLum.add(0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]);
            }
        float medianLum = 255;
        if (knownLum.size() >= 20) {
            java.util.Collections.sort(knownLum);
            medianLum = knownLum.get(knownLum.size() / 2);
        }
        boolean excludeBright = medianLum < 120f;
        for (int y = 0; y < rh; y++)
            for (int x = 0; x < rw; x++) {
                if (mask[(y0 + y) * w + x0 + x] != 0) continue;
                float[] c = cur[y0 + y][x0 + x];
                float l = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2];
                if (excludeBright && l > medianLum + 70f) continue; // 疑似相邻白字，不作边界
                wKnown[y][x] = 1f;
                sr[y][x] = c[0];
                sg[y][x] = c[1];
                sb[y][x] = c[2];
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
        if (props.isVerbose()) {
            // 探针：窗口/mask 规模 + 填充后 mask 区逐行亮度（定位亮带残影）
            int maskTop = -1, maskBottom = -1;
            int[] rowCnt = new int[rh];
            for (int i = 0; i < n; i++) {
                int y = idx[i] / rw;
                rowCnt[y]++;
                if (maskTop < 0) maskTop = y;
                maskBottom = y;
            }
            StringBuilder rows = new StringBuilder();
            StringBuilder preRows = new StringBuilder();
            float knownMax = 0;
            for (int y = 0; y < rh; y++) {
                for (int x = 0; x < rw; x++) {
                    if (mask[(y0 + y) * w + x0 + x] != 0) continue;
                    float[] c = cur[y0 + y][x0 + x];
                    float lum = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2];
                    if (lum > knownMax) knownMax = lum;
                }
            }
            for (int y = maskTop; y <= maskBottom; y++) {
                if (rowCnt[y] == 0) continue;
                double sum = 0, preSum = 0;
                int cnt = 0, hi = 0;
                for (int x = 0; x < rw; x++) {
                    if (mask[(y0 + y) * w + x0 + x] == 0) continue;
                    float[] c = cur[y0 + y][x0 + x];
                    double plum = 0.299 * c[0] + 0.587 * c[1] + 0.114 * c[2];
                    preSum += plum;
                    float[] f = buf[y][x];
                    double lum = 0.299 * f[0] + 0.587 * f[1] + 0.114 * f[2];
                    sum += lum;
                    cnt++;
                    if (lum > 90) hi++;
                }
                rows.append(' ').append(y0 + y).append(":").append((int) (sum / Math.max(1, cnt)))
                        .append('/').append(hi);
                preRows.append(' ').append(y0 + y).append(":").append((int) (preSum / Math.max(1, cnt)));
            }
            log.info("[harm-probe] box={} win=[{},{}x{},{}] maskRows={} knownMedian={} knownMax={}{}",
                    box, x0, y0, rw, rh, maskBottom - maskTop + 1,
                    String.format("%.0f", medianLum), (int) knownMax, rows);
            log.info("[harm-pre] {}{}", box, preRows);
        }
        for (int i = 0; i < n; i++) {
            int p = idx[i];
            System.arraycopy(buf[p / rw][p % rw], 0, cur[y0 + p / rw][x0 + p % rw], 0, 3);
        }
        return true;
    }

    // ==================================================== C. 纹理背景（LaMa 原生窗口）

    /**
     * P1-4：LaMa 推理失败/超时后回退到几何填充。
     * 先试环带平面，再试主色簇平面；都不成立时返回 false，由上层 skip。
     */
    private boolean fallbackAfterLamaTimeout(float[][][] cur, float[][][] px, byte[] mask,
                                             byte[] strokeMask, int w, int h, Rectangle box) {
        if (planeFillFromRing(cur, px, mask, w, h, box)) {
            log.warn("[box] {} -> LaMa 超时，回退 planeFillFromRing", box);
            return true;
        }
        if (flatFill(cur, px, mask, strokeMask, w, h, box)) {
            log.warn("[box] {} -> LaMa 超时，回退 flatFill", box);
            return true;
        }
        log.warn("[box] {} -> LaMa 超时且几何填充不可用，保留原像素", box);
        return false;
    }

    /** P1-4：带截止时间的 LaMa 填充；超时返回 false，且不写回任何部分结果。 */
    private boolean lamaFill(float[][][] cur, byte[] mask, int w, int h,
                             Rectangle box, long deadlineNanos, byte[] allLama) {
        int size = props.getWindowSize();
        int stride = props.getWindowStride();
        List<int[]> windows = windowsFor(box, w, h, size, stride, 24);

        double[][] acc = new double[h][w];
        double[][] acc1 = new double[h][w];
        double[][] acc2 = new double[h][w];
        double[][] wsum = new double[h][w];

        for (int[] win : windows) {
            if (System.nanoTime() >= deadlineNanos) {
                log.warn("[box] {} -> LaMa 超时（{}ms），放弃窗口推理", box, props.getLamaTimeoutMs());
                return false;
            }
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
                if (allLama != null) allLama[y * w + x] = 1;
            }
        return true;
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

    /**
     * 判断当前框是否走「实景照片」掩膜：面积够大 + 框外 6px 环带足够杂。
     *
     * <p>渐变底/纯色块（环带 Lab 标准差 < 8）继续用 v9 掩膜，避免把已经擦干净的氛围棒、
     * 迷你无人机暗底改坏；树林、山石、溪流这类照片背景才切到局部底色 + 墨色约束。</p>
     */
    private boolean isPhotoBox(float[][][] px, int w, int h, Rectangle box) {
        if (!props.isMaskPhotoEnabled()) return false;
        if (box.height < props.getMaskPhotoMinHeight()) return false;
        if ((long) box.width * box.height < props.getMaskPhotoMinArea()) return false;
        int x0 = Math.max(0, box.x - 6), y0 = Math.max(0, box.y - 6);
        int x1 = Math.min(w, box.x + box.width + 6), y1 = Math.min(h, box.y + box.height + 6);
        List<float[]> ring = new ArrayList<>();
        int step = 2;
        for (int y = y0; y < box.y; y += step)
            for (int x = x0; x < x1; x += step) ring.add(lab(px[y][x]));
        for (int y = box.y + box.height; y < y1; y += step)
            for (int x = x0; x < x1; x += step) ring.add(lab(px[y][x]));
        for (int x = x0; x < box.x; x += step)
            for (int y = box.y; y < box.y + box.height; y += step) ring.add(lab(px[y][x]));
        for (int x = box.x + box.width; x < x1; x += step)
            for (int y = box.y; y < box.y + box.height; y += step) ring.add(lab(px[y][x]));
        return ring.size() >= 100 && spread(ring) >= props.getMaskPhotoSpread();
    }

    /** 笔画掩膜：环带背景估计（Lab）+ 距离场 Otsu + 反锯齿软带 + 外扩到纯背景 */
    private byte[] strokeMask(float[][][] img, int w, int h, Rectangle box, int pad, boolean photo) {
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
        float[] ringBg = median(ringPix);
        float[] bg = ringBg;
        if (props.isVerbose())
            log.info("[mask-spread] {} {}", box, String.format("%.1f", spread(ringPix)));
        /*
         * 环带常取到框外的天空/白卡片：框内是深色树林时，整片背景都会被判成“远离背景色”。
         * 同时取框内中位色做候选，用「框内像素到候选色的中位距离」选更贴近多数像素的那个。
         */
        List<float[]> innerPix = new ArrayList<>();
        int step = Math.max(1, (int) Math.round(Math.sqrt((double) rw * rh / 60000.0)));
        for (int y = 0; y < rh; y += step)
            for (int x = 0; x < rw; x += step)
                innerPix.add(lab(img[y0 + y][x0 + x]));
        if (photo && !innerPix.isEmpty()) {
            // 实景模式直接用框内中位色做全局参照，局部网格再按“离它更近的一半”取底色
            bg = median(innerPix);
        } else if ("auto".equalsIgnoreCase(props.getMaskBg()) && !innerPix.isEmpty()) {
            float[] innerBg = median(innerPix);
            double ringScore = medianDistance(innerPix, ringBg);
            double innerScore = medianDistance(innerPix, innerBg);
            bg = innerScore <= ringScore ? innerBg : bg;
            if (props.isVerbose())
                log.info("[mask-bg] {} ring={} inner={} 中位距离 {} vs {}",
                        box, Arrays.toString(ringBg), Arrays.toString(innerBg),
                        String.format("%.1f", ringScore), String.format("%.1f", innerScore));
        }

        float[] d = new float[rw * rh];
        int localCs = Math.max(24, Math.min(80, Math.min(rw, rh) / 3));
        boolean useLocal = photo || "local".equalsIgnoreCase(props.getMaskBg());
        float[][][] local = useLocal ? localBackground(img, x0, y0, rw, rh, bg, localCs) : null;
        int cs = localCs;
        int cw = local == null ? 0 : local[0].length;
        int ch = local == null ? 0 : local.length;
        float dmin = Float.MAX_VALUE, dmax = -Float.MAX_VALUE;
        for (int y = 0; y < rh; y++) {
            int iy0 = 0, iy1 = 0;
            float ty = 0;
            if (local != null) {
                float gy = (y - cs * 0.5f) / cs;
                int iy = (int) Math.floor(gy);
                ty = Math.max(0f, Math.min(1f, gy - iy));
                iy0 = Math.max(0, Math.min(ch - 1, iy));
                iy1 = Math.max(0, Math.min(ch - 1, iy + 1));
            }
            for (int x = 0; x < rw; x++) {
                float[] lab = lab(img[y0 + y][x0 + x]);
                float dist;
                if (local == null) {
                    dist = (float) Math.sqrt(sq(lab[0] - bg[0], lab[1] - bg[1], lab[2] - bg[2]));
                } else {
                    float gx = (x - cs * 0.5f) / cs;
                    int ix = (int) Math.floor(gx);
                    float tx = Math.max(0f, Math.min(1f, gx - ix));
                    int ix0 = Math.max(0, Math.min(cw - 1, ix));
                    int ix1 = Math.max(0, Math.min(cw - 1, ix + 1));
                    float[] c00 = local[iy0][ix0], c10 = local[iy0][ix1];
                    float[] c01 = local[iy1][ix0], c11 = local[iy1][ix1];
                    float bl = lerp2(c00[0], c10[0], c01[0], c11[0], tx, ty);
                    float ba = lerp2(c00[1], c10[1], c01[1], c11[1], tx, ty);
                    float bb = lerp2(c00[2], c10[2], c01[2], c11[2], tx, ty);
                    dist = (float) Math.sqrt(sq(lab[0] - bl, lab[1] - ba, lab[2] - bb));
                }
                d[y * rw + x] = dist;
                dmin = Math.min(dmin, dist);
                dmax = Math.max(dmax, dist);
            }
        }
        /*
         * 用 99.5 分位而不是 max 做归一化上限：单个高光/白点不会把整张距离场压扁，
         * 同时 0.995 仍落在笔画内部（大标题笔画像素占比远高于 0.5%）。
         */
        float[] sorted = d.clone();
        Arrays.sort(sorted);
        int hiIdx = Math.max(0, Math.min(sorted.length - 1, (int) Math.floor(0.995 * (sorted.length - 1))));
        float dHi = sorted[hiIdx];
        float span = Math.max(1e-4f, (photo ? dHi : dmax) - dmin);
        byte[] d8 = new byte[rw * rh];
        for (int i = 0; i < d.length; i++) {
            int v = Math.round((d[i] - dmin) / span * 255f);
            d8[i] = (byte) Math.max(0, Math.min(255, v));
        }

        int tOtsu = Math.max(otsu(d8), 45);
        int t = tOtsu;
        // 实景照片固定用「上 45% 距离」做种子，避免纹理边缘整片入掩膜
        double ratio = photo ? 0.45 : props.getMaskThresholdRatio();
        if (ratio > 0) {
            t = Math.max(tOtsu, (int) Math.round(255 * Math.min(1.0, ratio)));
        }

        byte[] m = new byte[rw * rh];
        double inkDelta = photo ? 20.0 : props.getMaskInkDelta();
        float[] ink = null;
        if (inkDelta > 0) {
            int topN = Math.max(30, (int) (d.length * 0.02));
            float dTop = sorted[Math.max(0, sorted.length - topN)];
            List<float[]> inkPix = new ArrayList<>();
            for (int i = 0; i < d.length; i++) {
                if (d[i] >= dTop) {
                    int y = i / rw, x = i % rw;
                    inkPix.add(lab(img[y0 + y][x0 + x]));
                }
            }
            ink = median(inkPix);
            /*
             * 墨色约束只对「中性字」有效：白/灰字的 a、b 都贴 128；
             * 红底渐变字、深棕标题的色度大，强行按墨色过滤会把笔画滤成碎片，
             * 这类框只借用局部底色，不做颜色裁剪。
             */
            if (ink != null && Math.hypot(ink[1] - 128, ink[2] - 128) > 22) {
                ink = null;
                if (props.isVerbose()) log.info("[mask-ink] {} 色度过高，跳过墨色约束", box);
            }
        }
        for (int y = 0; y < rh; y++) {
            for (int x = 0; x < rw; x++) {
                int i = y * rw + x;
                if ((d8[i] & 0xFF) <= t) continue;
                if (ink != null && colorDist(lab(img[y0 + y][x0 + x]), ink) > inkDelta) continue;
                m[i] = 1;
            }
        }
        if (props.isMaskDropLargeComponents() || photo) dropLargeComponents(m, rw, rh);
        byte[] dil3 = dilate(m, rw, rh, 3);
        for (int y = 0; y < rh; y++) {
            for (int x = 0; x < rw; x++) {
                int i = y * rw + x;
                if ((d8[i] & 0xFF) <= 0.55f * t || dil3[i] == 0) continue;
                if (ink != null && colorDist(lab(img[y0 + y][x0 + x]), ink) > inkDelta * 1.35) continue;
                m[i] = 1;
            }
        }
        if (props.isVerbose()) {
            int seeds = 0;
            for (byte v : m) if (v != 0) seeds++;
            log.info("[mask] {} t={} (otsu={} dHi={}) ink={} seed={} px / {}",
                    box, t, tOtsu, String.format("%.1f", dHi),
                    ink == null ? "-" : Arrays.toString(ink), seeds, rw * rh);
        }

        byte[] full = new byte[w * h];
        for (int y = 0; y < rh; y++)
            for (int x = 0; x < rw; x++)
                if (m[y * rw + x] != 0) full[(y0 + y) * w + (x0 + x)] = 1;
        return full;
    }

    /**
     * 32px 网格的局部背景色：每格只取「离全局背景色更近的那一半像素」的中位色。
     *
     * <p>白字压在树林上时，同一框里既有阳光下的黄绿树叶、又有阴影里的深绿，
     * 单一背景色无论取环带还是框内中位，都会让另一半背景变成「高距离」而整片入掩膜。
     * 每格先按到全局背景的距离排序，丢掉远的一半（大概率是笔画或强反光），
     * 再取近的一半中位色，就能同时得到亮处和暗处的局部底色。最后双线性插值到像素。</p>
     */
    private float[][][] localBackground(float[][][] img, int x0, int y0, int rw, int rh,
                                        float[] globalBg, int cs) {
        int cw = (rw + cs - 1) / cs, ch = (rh + cs - 1) / cs;
        float[][][] out = new float[ch][cw][];
        for (int cy = 0; cy < ch; cy++) {
            for (int cx = 0; cx < cw; cx++) {
                int sx0 = cx * cs, sy0 = cy * cs;
                int sx1 = Math.min(rw, sx0 + cs), sy1 = Math.min(rh, sy0 + cs);
                List<float[]> pix = new ArrayList<>();
                float[] ds = new float[((sx1 - sx0 + 1) / 2 + 1) * ((sy1 - sy0 + 1) / 2 + 1)];
                int n = 0;
                for (int y = sy0; y < sy1; y += 2) {
                    for (int x = sx0; x < sx1; x += 2) {
                        float[] lab = lab(img[y0 + y][x0 + x]);
                        pix.add(lab);
                        ds[n++] = (float) Math.sqrt(sq(lab[0] - globalBg[0], lab[1] - globalBg[1],
                                lab[2] - globalBg[2]));
                    }
                }
                if (n == 0) {
                    out[cy][cx] = globalBg;
                    continue;
                }
                float[] sorted = Arrays.copyOf(ds, n);
                Arrays.sort(sorted);
                float med = sorted[n / 2];
                List<float[]> near = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    if (ds[i] <= med) near.add(pix.get(i));
                }
                out[cy][cx] = median(near);
            }
        }
        return out;
    }

    private static float lerp2(float v00, float v10, float v01, float v11, float tx, float ty) {
        float a = v00 + (v10 - v00) * tx;
        float b = v01 + (v11 - v01) * tx;
        return a + (b - a) * ty;
    }

    private double colorDist(float[] a, float[] b) {
        return Math.sqrt(sq(a[0] - b[0], a[1] - b[1], a[2] - b[2]));
    }

    /** 一组 Lab 颜色的通道标准差均值：低成本背景粗糙度，用来区分渐变底与实景照片 */
    private double spread(List<float[]> pix) {
        double total = 0;
        for (int c = 0; c < 3; c++) {
            double mean = 0;
            for (float[] p : pix) mean += p[c];
            mean /= pix.size();
            double ss = 0;
            for (float[] p : pix) ss += (p[c] - mean) * (p[c] - mean);
            total += Math.sqrt(ss / pix.size());
        }
        return total / 3;
    }

    /** 一批颜色的中位距离：衡量某个候选背景色是否覆盖了这堆像素里的「多数」 */
    private double medianDistance(List<float[]> pixels, float[] c) {
        float[] ds = new float[pixels.size()];
        for (int i = 0; i < ds.length; i++) {
            float[] p = pixels.get(i);
            ds[i] = (float) Math.sqrt(sq(p[0] - c[0], p[1] - c[1], p[2] - c[2]));
        }
        Arrays.sort(ds);
        return ds[ds.length / 2];
    }

    /**
     * 去掉「不可能是单个字形」的巨型连通块。
     *
     * <p>高纹理背景经 Otsu 后常留下成片的树叶/天空斑块，面积能到框的 40%；
     * 汉字单字连通块通常只占框的 1%–8%。面积超过框 12% 或同时超过框宽 75%、高 75% 的
     * 连通块直接删除，避免整块矩形被 LaMa 涂成平色。</p>
     */
    private void dropLargeComponents(byte[] m, int rw, int rh) {
        int n = rw * rh;
        byte[] seen = new byte[n];
        int[] stack = new int[n];
        long maxArea = Math.max(3000L, (long) (n * 0.12));
        int maxW = Math.max(24, (int) (rw * 0.75));
        int maxH = Math.max(24, (int) (rh * 0.75));
        for (int i = 0; i < n; i++) {
            if (m[i] == 0 || seen[i] != 0) continue;
            int top = 0;
            stack[top++] = i;
            seen[i] = 1;
            int minX = rw, maxX = -1, minY = rh, maxY = -1;
            int cnt = 0;
            while (top > 0) {
                int p = stack[--top];
                cnt++;
                int x = p % rw, y = p / rw;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
                int[] nb = {p - 1, p + 1, p - rw, p + rw};
                for (int q : nb) {
                    if (q < 0 || q >= n || m[q] == 0 || seen[q] != 0) continue;
                    seen[q] = 1;
                    stack[top++] = q;
                }
            }
            int bw = maxX - minX + 1, bh = maxY - minY + 1;
            if (cnt > maxArea || (bw > maxW && bh > maxH)) {
                // 重新遍历连通块清掉；避免额外保存像素列表
                int seed = i;
                top = 0;
                stack[top++] = seed;
                m[seed] = 0;
                while (top > 0) {
                    int p = stack[--top];
                    int[] nb = {p - 1, p + 1, p - rw, p + rw};
                    for (int q : nb) {
                        if (q < 0 || q >= n || m[q] == 0) continue;
                        m[q] = 0;
                        stack[top++] = q;
                    }
                }
            }
        }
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

    /** 腐蚀：借反相-膨胀-反相实现，k 为核直径；用于取「可信已填区域核心」。 */
    private byte[] erode(byte[] m, int w, int h, int k) {
        byte[] inv = new byte[w * h];
        for (int i = 0; i < inv.length; i++) inv[i] = (byte) (m[i] == 0 ? 1 : 0);
        byte[] dil = dilate(inv, w, h, k);
        byte[] out = new byte[w * h];
        for (int i = 0; i < out.length; i++) out[i] = (byte) (dil[i] == 0 ? 1 : 0);
        return out;
    }

    // ==================================================== 白描边胶囊框检测

    /**
     * 在 box 周围环带里找白色描边胶囊框（pill）的外接框。
     *
     * <p>标注 pill 是「白色圆角描边 + 深色底 + 白字」，OCR 框只覆盖框内文字，
     * 描边在框外。判据（全部满足才返回外接框）：</p>
     * <ol>
     *   <li>上或下环带存在「横贯亮线」：行内最长连续亮段（容 2px 缺口）
     *       ∈ [0.6×框宽, 框宽+2R]——框线横贯 pill；竖直引线一行只占 1-2px，
     *       商品长边远超上限，都不会命中；</li>
     *   <li>上下都命中时 pill 高 ∈ [0.3×框高, 2R]（矮条/长条都不像标注框）；</li>
     *   <li>命中行的亮段 x 范围 ∈ [0.6×框宽, 框宽+2R]；</li>
     *   <li>外接框面积 ∈ (框面积, max(6×框面积, 15000)]；</li>
     *   <li>外接框内亮像素占比 ≤ 0.45（细线+深底才像 pill，罩住大片白物则放弃）；</li>
     *   <li>外接框外扩 6px 环带暗像素占比 ≥ 0.55（暗背景上的白框才可信）。</li>
     * </ol>
     *
     * @return pill 外接框；未命中返回 null
     */
    private Rectangle detectPillOutline(float[][][] px, int w, int h, Rectangle box) {
        final int R = 30;
        final float BRIGHT = 170f;
        // x 环带也多留 8px：圆角弧可超出 box+R（遥控杆实测弧尾 x178 > box.x+w+R=174），
        // 竖向带 bbox 扫描截断会漏弧尾 2-3px
        int x0 = Math.max(0, box.x - R - 8), x1 = Math.min(w, box.x + box.width + R + 8);
        // bright 带扩到 ±2R：单边命中后要向另一侧延伸搜索完整 pill（延伸上限 = 命中行±(boxH+2R)）
        int y0 = Math.max(0, box.y - 2 * R - 8), y1 = Math.min(h, box.y + box.height + 2 * R + 8);
        if (x1 - x0 <= box.width + 8 || y1 - y0 <= box.height + 8) return null;
        int ww = x1 - x0;
        boolean[][] bright = new boolean[y1 - y0][ww];
        for (int y = y0; y < y1; y++) {
            float[][] row = px[y];
            boolean[] brow = bright[y - y0];
            for (int x = x0; x < x1; x++) {
                brow[x - x0] = (row[x][0] + row[x][1] + row[x][2]) / 3f >= BRIGHT;
            }
        }
        int rowMin = (int) (box.width * 0.6);
        int rowMax = box.width + 2 * R;
        // 初搜范围仍是 box±R 环带：扩大的 bright 只供延伸搜索使用，远处描边不参与初搜
        int topRow = findOutlineRow(bright, y0, Math.max(y0, box.y - R), box.y - 2, ww, rowMin, rowMax);
        // pill 下边可能在 OCR 框内部（框比 pill 高时），下环带找不到就补搜框底部几行
        int bottomRow = findOutlineRow(bright, y0, box.y + box.height + 2,
                Math.min(y1, box.y + box.height + R), ww, rowMin, rowMax);
        if (bottomRow < 0) {
            bottomRow = findOutlineRow(bright, y0, box.y + box.height - 4,
                    box.y + box.height + 2, ww, rowMin, rowMax);
        }
        if (topRow < 0 && bottomRow < 0) return null;
        /*
         * 单边命中时向另一侧延伸搜索完整 pill（主图-4「前进后退/左右侧飞」实测）：
         * 两行 pill 高 81px，单行 OCR 框（h=33）的环带 R=30 只能碰到一条描边，
         * fallback 外接框只有半截 pill。两个相邻 OCR 框各擦半截时，前框的调和
         * 边界紧贴后框未擦的白字辉光，迭代把亮色扩散进填充区，留下横贯亮带。
         * 延伸候选必须与命中行亮段 x 对齐（描边横贯 pill、字行只居中——
         * 「左右侧飞」亮段 x660-740 vs 描边 x632-764，判据可区分）；
         * 延伸上限 = 命中行 ± (boxH+2R)，与下方 pillH 门禁同源。
         */
        int[] probeSpan = rowSpanAt(bright[(topRow >= 0 ? topRow : bottomRow) - y0], x0);
        if (probeSpan == null) return null;
        if (topRow >= 0 && bottomRow < 0) {
            bottomRow = findOutlineRowAligned(bright, y0, x0, topRow + 4,
                    Math.min(y1, topRow + box.height + 2 * R + 4), ww, rowMin, rowMax,
                    probeSpan[0], probeSpan[1]);
        } else if (bottomRow >= 0 && topRow < 0) {
            topRow = findOutlineRowAligned(bright, y0, x0,
                    Math.max(y0, bottomRow - box.height - 2 * R - 4), bottomRow - 3, ww, rowMin, rowMax,
                    probeSpan[0], probeSpan[1]);
        }
        if (topRow >= 0 && bottomRow >= 0) {
            int pillH = bottomRow - topRow;
            // 上限 = 框高+2R：框线必然在 box±R 环带内，两行 pill（油门/遥控杆 70px）也覆盖
            if (pillH < (int) (box.height * 0.3) || pillH > box.height + 2 * R) return null;
        }
        // 亮段 x 范围取自命中行：横贯 pill 宽度，左右端点即 pill 左右描边外缘
        int probeRow = topRow >= 0 ? topRow : bottomRow;
        int minX = -1, maxX = -1;
        boolean[] brow = bright[probeRow - y0];
        for (int x = x0; x < x1; x++) {
            if (brow[x - x0]) {
                if (minX < 0) minX = x;
                maxX = x;
            }
        }
        int py0 = topRow >= 0 ? topRow - 2 : box.y - 6;
        int py1 = bottomRow >= 0 ? bottomRow + 3 : box.y + box.height + 6;
        /*
         * 命中行只测到直线段端点：pill 左右圆角弧在行亮段范围之外
         * （遥控杆实测：直线段 x 48-168，弧达 x 35-178）。竖向带内的
         * 亮像素 bbox 才是 pill 完整轮廓；引线竖穿带内只加 1-2px 宽，
         * 不会把 bbox 拉出 pill 之外。
         */
        int bMinX = -1, bMaxX = -1;
        int bandTop = Math.max(y0, py0), bandBottom = Math.min(y1, py1);
        StringBuilder bandDump = new StringBuilder();
        for (int y = bandTop; y < bandBottom; y++) {
            boolean[] row = bright[y - y0];
            int rmn = -1, rmx = -1, rcnt = 0;
            for (int x = x0; x < x1; x++) {
                if (row[x - x0]) {
                    rcnt++;
                    if (bMinX < 0 || x < bMinX) bMinX = x;
                    if (bMaxX < 0 || x > bMaxX) bMaxX = x;
                    if (rmn < 0) rmn = x;
                    rmx = x;
                }
            }
            if (props.isVerbose()) {
                bandDump.append(' ').append(y).append(":[")
                        .append(rmn).append(',').append(rmx).append(')').append(rcnt);
            }
        }
        if (props.isVerbose()) {
            log.info("[pill-band] box={} band=[{},{}){}", box, bandTop, bandBottom, bandDump);
        }
        if (bMinX >= 0 && bMaxX - bMinX <= rowMax) {
            minX = bMinX;
            maxX = bMaxX;
        }
        // 拒绝原因统一收集：一次运行就能对比所有框的判定（v 门禁逐一过）
        long boxArea = (long) box.width * box.height;
        String reject = null;
        Rectangle pbox = null;
        double pillBright = 0, ringDark = 0;
        int span = minX < 0 ? -1 : maxX - minX;
        if (minX < 0) {
            reject = "probe-row-no-bright";
        } else if (span < rowMin || span > rowMax) {
            reject = "span=" + span + " expect=[" + rowMin + "," + rowMax + "]";
        } else {
            pbox = new Rectangle(minX - 2, py0, span + 5, py1 - py0)
                    .intersection(new Rectangle(0, 0, w, h));
            long area = (long) pbox.width * pbox.height;
            pillBright = brightRatio(px, pbox);
            Rectangle ring = new Rectangle(pbox.x - 6, pbox.y - 6,
                    pbox.width + 12, pbox.height + 12).intersection(new Rectangle(0, 0, w, h));
            ringDark = darkRatio(px, ring, pbox);
            if (area <= boxArea || area > Math.max(boxArea * 6, 15000)) {
                reject = "area=" + area + " boxArea=" + boxArea
                        + " cap=" + Math.max(boxArea * 6, 15000);
            } else if (pillBright > 0.45) {
                reject = "bright=" + String.format("%.2f", pillBright);
            } else if (ringDark < 0.55) {
                reject = "ringDark=" + String.format("%.2f", ringDark);
            }
        }
        if (props.isVerbose()) {
            log.info("[pill-probe] box={} top={} bottom={} bandX=[{},{}] span={} pbox={} bright={} ringDark={} {}",
                    box, topRow, bottomRow, bMinX, bMaxX, span, pbox,
                    String.format("%.2f", pillBright), String.format("%.2f", ringDark),
                    reject == null ? "ACCEPT" : "REJECT " + reject);
        }
        return reject == null ? pbox : null;
    }

    /** 在 [from, to) 行范围里找第一条「横贯亮线」行（最长连续亮段 ∈ [min, max]）。 */
    private static int findOutlineRow(boolean[][] bright, int y0, int from, int to,
                                      int ww, int min, int max) {
        int a = Math.max(0, from - y0), b = Math.min(bright.length, to - y0);
        for (int i = a; i < b; i++) {
            int run = longestBrightRun(bright[i], ww);
            if (run >= min && run <= max) return y0 + i;
        }
        return -1;
    }

    /**
     * 延伸搜索：在 [from, to) 找横贯亮线行，且亮段 x 范围与参考行对齐
     * （描边上下两线 x 端点一致；字行只居中，x 端点差十几像素以上）。
     */
    private static int findOutlineRowAligned(boolean[][] bright, int y0, int x0, int from, int to,
                                             int ww, int min, int max, int refMinX, int refMaxX) {
        int a = Math.max(0, from - y0), b = Math.min(bright.length, to - y0);
        for (int i = a; i < b; i++) {
            int run = longestBrightRun(bright[i], ww);
            if (run < min || run > max) continue;
            int[] span = rowSpanAt(bright[i], x0);
            if (span == null) continue;
            if (Math.abs(span[0] - refMinX) <= 15 && Math.abs(span[1] - refMaxX) <= 15) {
                return y0 + i;
            }
        }
        return -1;
    }

    /** 一行亮像素的绝对 x 范围（base 加到相对索引上）；无亮像素返回 null。 */
    private static int[] rowSpanAt(boolean[] row, int base) {
        int mn = -1, mx = -1;
        for (int x = 0; x < row.length; x++) {
            if (row[x]) {
                if (mn < 0) mn = x;
                mx = x;
            }
        }
        return mn < 0 ? null : new int[]{base + mn, base + mx};
    }

    /** 行内最长连续亮段（允许 ≤2px 缺口，容忍 JPEG 压缩断裂）。 */
    private static int longestBrightRun(boolean[] row, int to) {
        int best = 0, run = 0, gap = 0;
        for (int i = 0; i < to; i++) {
            if (row[i]) {
                run += gap + 1;
                gap = 0;
                best = Math.max(best, run);
            } else if (run > 0 && gap < 2) {
                gap++;
            } else {
                run = 0;
                gap = 0;
            }
        }
        return best;
    }

    /** 矩形内亮像素（均值 ≥170）占比。 */
    private double brightRatio(float[][][] px, Rectangle box) {
        long bright = 0, total = 0;
        for (int y = box.y; y < box.y + box.height; y++) {
            float[][] row = px[y];
            for (int x = box.x; x < box.x + box.width; x++) {
                total++;
                if ((row[x][0] + row[x][1] + row[x][2]) / 3f >= 170f) bright++;
            }
        }
        return total == 0 ? 1 : bright / (double) total;
    }

    /** ring 内排除 inner 后的暗像素（均值 <90）占比。 */
    private double darkRatio(float[][][] px, Rectangle ring, Rectangle inner) {
        long dark = 0, total = 0;
        for (int y = ring.y; y < ring.y + ring.height; y++) {
            float[][] row = px[y];
            for (int x = ring.x; x < ring.x + ring.width; x++) {
                if (inner.contains(x, y)) continue;
                total++;
                if ((row[x][0] + row[x][1] + row[x][2]) / 3f < 90f) dark++;
            }
        }
        return total == 0 ? 0 : dark / (double) total;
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

    /** 只统计框内（不含 padding）的掩膜像素，用于判断「胖掩膜」。 */
    private static int countInBox(byte[] mask, int w, Rectangle box) {
        int n = 0;
        int y0 = Math.max(0, box.y);
        int y1 = Math.min(mask.length / w, box.y + box.height);
        int x0 = Math.max(0, box.x);
        int x1 = Math.min(w, box.x + box.width);
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                if (mask[y * w + x] != 0) n++;
            }
        }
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













