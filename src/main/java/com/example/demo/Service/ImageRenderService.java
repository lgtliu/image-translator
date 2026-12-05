package com.example.demo.service;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.LayoutProperties;
import com.example.demo.edit.EditableBlock;
import com.example.demo.inpaint.InpaintGate;
import com.example.demo.inpaint.InpaintReport;
import com.example.demo.inpaint.RefinedEraser;
import com.example.demo.layout.BlockRole;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.OcrBlock;
import com.example.demo.layout.OcrRow;
import com.example.demo.layout.TextBudgetSplitter;
import com.example.demo.layout.TextSlot;
import com.example.demo.model.OcrLine;
import com.example.demo.model.DamageReport;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 图片回写服务：把译文「贴」回原图对应的文本框里。
 *
 * <p>这是整个流程中最贴近视觉效果的环节，需要处理三个核心问题：</p>
 * <ol>
 *   <li><b>擦除原文</b>：直接用纯白矩形覆盖会破坏深色/彩色背景，
 *       因此采样文本框周围的像素中位色作为底色（见 {@link #sampleBackground}）；</li>
 *   <li><b>自适应排版</b>：译文长度与原文往往不同（中译英通常变长），
 *       需要动态缩小字号并按需换行，才能塞进原来的框里（见 {@link #drawFittedText}）；</li>
 *   <li><b>可读性</b>：根据底色亮度自动选择深色或白色文字，
 *       保证在深底浅底上都看得清。</li>
 * </ol>
 *
 * <p><b>文字擦除统一走 LaMa：</b></p>
 * <ol>
 *   <li>{@link LamaInpaintService}：LaMa ONNX 图像修复，所有背景类型都优先使用；</li>
 *   <li>降级：仅当模型不可用或推理失败时，才采样背景色 + 色块覆盖。</li>
 * </ol>
 * <p>两种方案都只替换文字区域，绘制译文的逻辑完全一致。</p>
 */
@Service
public class ImageRenderService {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(ImageRenderService.class);

    private final LamaInpaintService lamaInpaint;
    /** 出图前的残影自动抽检（A4-3），只告警不改像素。 */
    private final InpaintQualityAuditor qualityAuditor;
    /** 擦除门禁（方案阶段1）：gate 开启时「擦不干净就不画」。 */
    private final InpaintGate inpaintGate;
    /** LaMa 配置，读取门禁开关。 */
    private final LamaProperties lamaProperties;
    /** 版面引擎（阶段2）：layout.v2 开启时按「块—行—槽位」排版。 */
    private final LayoutEngine layoutEngine;
    /** 版面配置。 */
    private final LayoutProperties layoutProperties;
    /** 无损擦除器（v9）：原生分辨率窗口 + 三路策略，替代缩放版 LaMa。 */
    private final RefinedEraser refinedEraser;
    /** 无损擦除开关与参数。 */
    private final com.example.demo.config.RefineProperties refineProperties;
    /** 出图前的成图损伤检测（残留/补丁/越界），只报告不改像素。 */
    private final ImageDamageDetector damageDetector;

    public ImageRenderService(LamaInpaintService lamaInpaint, InpaintQualityAuditor qualityAuditor,
                              InpaintGate inpaintGate, LamaProperties lamaProperties,
                              LayoutEngine layoutEngine, LayoutProperties layoutProperties,
                              RefinedEraser refinedEraser,
                              com.example.demo.config.RefineProperties refineProperties,
                              ImageDamageDetector damageDetector) {
        this.lamaInpaint = lamaInpaint;
        this.qualityAuditor = qualityAuditor;
        this.inpaintGate = inpaintGate;
        this.lamaProperties = lamaProperties;
        this.layoutEngine = layoutEngine;
        this.layoutProperties = layoutProperties;
        this.refinedEraser = refinedEraser;
        this.refineProperties = refineProperties;
        this.damageDetector = damageDetector;
    }

    /**
     * 把译文逐行回写到图片上，返回一张新的图片（不修改原图对象）。
     *
     * @param source       原始图片
     * @param lines        OCR 识别出的文本行（提供目标框）
     * @param translations 与 lines 一一对应的译文
     * @param targetLang   目标语言，用于选择合适的字体
     * @return 回写后的新图片，RGB 格式
     */
    public BufferedImage render(BufferedImage source, List<OcrLine> lines,
                                List<String> translations, String targetLang) {
        return renderDetailed(source, lines, translations, targetLang).image();
    }

    /**
     * 渲染结果的完整形态：除图片外还携带擦除门禁告警与跳过块数，
     * 由 pipeline 汇总进响应的 warnings / needsReview（方案 3.2 / 3.9）。
     *
     * @param image       回写后的图片
     * @param warnings    面向用户的告警列表（如 needsReview）
     * @param skipCount   因擦除失败保留原文、未绘制译文的行数
     * @param damage      成图损伤检测报告（残留/补丁/越界）
     */
    public record RenderOutcome(BufferedImage image, List<String> warnings, int skipCount,
                                com.example.demo.model.DamageReport damage) {
    }

    /**
     * 可编辑渲染结果：除成图外，还带上「擦除后的底图」与逐块绘制参数。
     *
     * <p>底图是原文已擦除、译文尚未绘制的版本。它与文本块一起构成可编辑会话，
     * 用户改词或改字号时，服务端以底图为画布整体重绘，而不是在成图上反复描字。</p>
     *
     * @param image     回写后的成图
     * @param base      擦除后、未绘制译文的底图（与成图同尺寸）
     * @param blocks    实际绘制的文本块（id、坐标、译文、实际字号、颜色、对齐）
     * @param warnings  面向用户的告警列表
     * @param skipCount 因擦除失败保留原文、未绘制译文的行数
     * @param damage    成图损伤检测报告
     */
    public record EditableOutcome(BufferedImage image, BufferedImage base,
                                  List<EditableBlock> blocks, List<String> warnings,
                                  int skipCount, com.example.demo.model.DamageReport damage) {
    }

    /**
     * 把译文逐行回写到图片上（带告警汇总），返回渲染结果。
     *
     * <p>内存优化 P1-2：入口只创建<b>唯一一张</b>工作图（原图副本），
     * 擦除、残影回贴、译文绘制全部作用在它上面。旧实现里擦除复制一张、
     * 输出画布再一张、残影回退再复制一张，最多 3 张 4B/px 全图同时存活。</p>
     */
    public RenderOutcome renderDetailed(BufferedImage source, List<OcrLine> lines,
                                        List<String> translations, String targetLang) {
        EditableOutcome outcome = renderEditable(source, lines, translations, targetLang);
        return new RenderOutcome(outcome.image(), outcome.warnings(), outcome.skipCount(),
                outcome.damage());
    }

    /**
     * 与 {@link #renderDetailed} 同一套流程，额外产出底图与可编辑文本块。
     *
     * <p>绘制阶段顺手把「画到哪个框、用了多大字号、什么颜色、什么对齐」记进
     * {@link EditableBlock}，因此后续重绘拿同一份参数就能画出一样的图——
     * 不需要从像素里猜样式。</p>
     */
    public EditableOutcome renderEditable(BufferedImage source, List<OcrLine> lines,
                                          List<String> translations, String targetLang) {
        return renderEditable(source, lines, translations, targetLang, List.of());
    }

    /**
     * 可编辑翻译主入口（带 noop 保护区）。
     *
     * <p>{@code protectedBoxes} 是「译文=原文」行的外接框：这些行承诺原像素零损耗，
     * 但擦除框（6px 外扩 + 漏检半行扩展）可能伸进它们的区域。擦除前对每个框做
     * 矩形减法，保证保护区不被邻近行的擦除动作破坏（详情-24「202273」实测）。</p>
     */
    public EditableOutcome renderEditable(BufferedImage source, List<OcrLine> lines,
                                          List<String> translations, String targetLang,
                                          List<Rectangle> protectedBoxes) {
        // 用图片边界对文本框做裁剪，防止模型给出的框越界导致绘制异常
        Rectangle imageBounds = new Rectangle(0, 0, source.getWidth(), source.getHeight());
        int count = Math.min(lines.size(), translations.size());

        /*
         * layout.v2：合并过的语义单元（多行标题/短语）只用于翻译上下文，
         * 绘制必须还原成原始视觉行——否则整块的合并高度会被当成一行字高，
         * 画成一行压满全宽的巨字（P0-02 的根因之一）。
         */
        List<OcrLine> renderLines = lines;
        List<String> renderTexts = translations;
        /*
         * 擦除用的行列表必须与绘制分开：去重（丢掉「被后续行拼出整句」的那一行）
         * 只应影响绘制，如果连擦除一起去掉，被丢的那块原文会原样留在图上
         * （详情-2 马克杯的 WORLD'S 就残留成了英文）。
         */
        List<OcrLine> eraseLines = lines;
        List<OcrLine> eraseUnits = lines;
        if (layoutEngine.enabled() && count > 0) {
            List<RenderRow> expanded = expandRows(lines, translations);
            List<RenderRow> drawRows = mergeDuplicateNeighbors(dropSupersededRows(expanded));
            eraseLines = new ArrayList<>(expanded.size());
            eraseUnits = new ArrayList<>(expanded.size());
            for (RenderRow row : expanded) {
                eraseLines.add(row.line());
                eraseUnits.add(row.unit());
            }
            renderLines = new ArrayList<>(drawRows.size());
            renderTexts = new ArrayList<>(drawRows.size());
            for (RenderRow row : drawRows) {
                renderLines.add(row.line());
                renderTexts.add(row.text());
            }
            count = renderLines.size();
        }

        // 第 1 步：擦除原文。擦除、残影回贴直接作用在唯一的工作图上
        BufferedImage work = copyImage(source);
        EraseResult erased = eraseText(work, source, eraseLines, eraseUnits, imageBounds,
                eraseLines.size(), protectedBoxes == null ? List.of() : protectedBoxes);

        // 门禁/LaMa 路径返回的是服务生成的新图，把它贴回工作图（这些临时图随后即可回收）
        BufferedImage cleaned = erased.image();
        if (cleaned != work) {
            Graphics2D wg = work.createGraphics();
            try {
                wg.drawImage(cleaned, 0, 0, null);
            } finally {
                wg.dispose();
            }
        }

        // 第 1.5 步：留一张「擦除后、未写字」的底图，供可编辑重绘当画布。
        // 必须在绘制前复制——之后绘制的每一步都会污染工作图。
        BufferedImage baseImage = copyImage(work);

        /*
         * 第 1.6 步：成图损伤检测。检测对象是「原图 vs 擦除底图」，
         * 因此必须在绘制译文之前做：译文本身不属于损伤。
         */
        DamageReport damage = damageDetector.audit(source, baseImage, erased.boxes(), imageBounds,
                erased.eraseMask());
        List<String> renderWarnings = new ArrayList<>(erased.warnings());
        for (DamageReport.Issue issue : damage.issues()) {
            renderWarnings.add("damage:" + issue.type() + "@" + issue.x() + "," + issue.y());
        }

        /*
         * P0-1：损伤检测升级为绘制门禁。
         *
         * 旧实现只看 erased.skip()——擦除器「静默跳过」时它仍是 false，译文直接压在
         * 原文上形成双层文字。现在三道闸门合并成 drawSkip：
         *   1) 擦除端显式 skip（门禁失败/noop 保护/残影回退）；
         *   2) 原图与擦除底图在该行框内零像素变更 → 说明根本没擦；
         *   3) damage 严重度达标 → 残留/平涂/色偏属于交付风险，保留原文。
         */
        boolean[] drawSkip = lamaProperties.isDrawGateEnabled()
                ? buildDrawSkip(eraseLines, renderLines, erased.skip(),
                        source, baseImage, damage, imageBounds, renderWarnings)
                : mapEraseSkipOnly(eraseLines, renderLines, erased.skip());
        int skipCount = 0;
        for (boolean skipped : drawSkip) {
            if (skipped) skipCount++;
        }

        // 第 2 步：直接在工作图上绘制译文，不再新建输出画布
        List<EditableBlock> blocks = new ArrayList<>();
        Graphics2D g = work.createGraphics();
        try {
            // 开启抗锯齿，让重绘文字边缘平滑，不至于和原图文字风格差异过大
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

            Font base = chooseFont(targetLang);
            float[] fitted = new float[count];
            Rectangle[] boxes = new Rectangle[count];
            String[] texts = new String[count];

            // 第一遍：清洗文本并计算每个框的适配字号
            for (int i = 0; i < count; i++) {
                Rectangle box = renderLines.get(i).getBounds().intersection(imageBounds);
                boxes[i] = box;
                // 过小的框通常是噪声识别结果；擦除门禁失败的框保留原文，不绘制译文
                if (box.width < 4 || box.height < 4 || drawSkip[i]) {
                    continue;
                }
                texts[i] = sanitizeText(renderTexts.get(i));
                if (texts[i].isBlank()) {
                    continue;
                }
                fitted[i] = fitFontSize(g, texts[i], box, base);
            }
            // 第二遍：同一视觉行的元素统一字号（P0-04 同排标签字号忽大忽小）。
            // layout.v2 开启时字号已受原行高封顶，不做整行统一
            boolean v2 = layoutEngine.enabled();
            TextSlot[] slots = null;
            if (v2) {
                // 阶段2：按「块—行—槽位」排版。先把有效行分组为语义块，
                // 再为每行规划槽位（字号上限 = min(行高×1.05, 块最大字形×1.15)）
                slots = new TextSlot[count];
                List<OcrLine> validLines = new ArrayList<>();
                List<Integer> validIndexes = new ArrayList<>();
                for (int i = 0; i < count; i++) {
                    if (texts[i] != null && !texts[i].isBlank() && !drawSkip[i]) {
                        validLines.add(renderLines.get(i));
                        validIndexes.add(i);
                    }
                }
                List<LayoutEngine.BlockGroup> groups =
                        layoutEngine.group(validLines, imageBounds.height);
                List<Rectangle> occupied = new ArrayList<>();
                for (LayoutEngine.BlockGroup group : groups) {
                    occupied.add(group.block().bounds());
                }
                for (LayoutEngine.BlockGroup group : groups) {
                    OcrBlock block = group.block();
                    List<Integer> lineIdx = group.lineIndexes();
                    for (int k = 0; k < lineIdx.size(); k++) {
                        OcrRow row = block.rows().get(k);
                        TextSlot slot = layoutEngine.slot(row, block, imageBounds);
                        if (slot.vertical()) {
                            /*
                             * P1-2：竖排只用于孤立标签——左右 1.5×框宽内有其它块时不旋转，
                             * 避免长句旋转后横跨正文。扩宽只在下方同色且无遮挡时启用。
                             */
                            if (!isolatedVertical(slot.bounds(), occupied, block.bounds())) {
                                slot = new TextSlot(slot.bounds(), slot.capFont(), slot.minFont(),
                                        slot.maxLines(), slot.alignment(), 0f);
                            } else {
                                Rectangle enlarged = layoutEngine.expandVertical(slot.bounds());
                                if (verticalExpandSafe(enlarged, slot.bounds(), source,
                                        occupied, block.bounds(), imageBounds)) {
                                    slot = slot.withBounds(enlarged);
                                }
                            }
                        }
                        /*
                         * P1-1：标题扩宽。只对 TITLE 或大字号短块生效，
                         * 且扩宽区必须与其它块不相交、环带同色率达标。
                         */
                        if (!slot.vertical() && eligibleTitleExpansion(block, slot)) {
                            Rectangle expanded = expandTitleBounds(slot.bounds(), source,
                                    occupied, block.bounds(), imageBounds);
                            if (expanded != null) {
                                slot = slot.withBounds(expanded);
                            }
                        }
                        slots[validIndexes.get(lineIdx.get(k))] = slot;
                    }
                }
            } else {
                unifyRowFontSizes(fitted, boxes);
            }

            // 第三遍：绘制，同时记录每块的绘制参数（可编辑重绘据此复现同一张图）
            for (int i = 0; i < count; i++) {
                if (texts[i] == null || texts[i].isBlank() || drawSkip[i]) {
                    continue;
                }
                Rectangle box = boxes[i];
                // 采样（已擦除的）背景色，据其亮度决定前景文字颜色
                Color background = sampleBackground(work, box);
                Color foreground = luminance(background) > 150
                        ? new Color(24, 24, 24)  // 浅底用近黑字
                        : Color.WHITE;            // 深底用白字

                // 原文已在 eraseText 中擦除，这里只绘制译文
                if (slots != null && slots[i] != null) {
                    TextSlot slot = slots[i];
                    /*
                     * P1-2：旋转由调用方统一施加，TextPainter 不感知 transform，
                     * 这样首轮渲染与 EditRenderService 重绘不会双重旋转。
                     */
                    if (slot.vertical() && slot.capFont() < layoutProperties.getVerticalMinFont()) {
                        renderWarnings.add("layout:tight@" + box.x + "," + box.y + ":min-font");
                        continue;
                    }
                    Rectangle paintBounds = slot.paintBounds();
                    TextSlot paintSlot = slot.withBounds(paintBounds);
                    java.awt.geom.AffineTransform oldTransform = g.getTransform();
                    com.example.demo.layout.TextPainter.PaintResult painted;
                    String paintedText = texts[i];
                    try {
                        if (slot.vertical()) {
                            g.rotate(Math.toRadians(slot.rotation()),
                                    slot.bounds().getCenterX(), slot.bounds().getCenterY());
                        }
                        // v2：槽位绘制（clip 保护 + 无水平压缩 + 字形校验 + 省略号兜底）
                        painted = layoutEngine.paintDetailed(g, paintedText, paintSlot,
                                foreground, base);
                        // 竖排/窄框短词回退：真实溢出时改用缩写表重绘一次
                        if (painted.overflow() && !com.example.demo.translate.TranslationPostProcessor
                                .isChinese(targetLang)) {
                            String compact = com.example.demo.translate.TranslationPostProcessor
                                    .compactForNarrow(renderLines.get(i).getText(), paintedText,
                                            slot.vertical());
                            if (compact != null && !compact.equals(paintedText)) {
                                restoreRegion(work, baseImage, slot.bounds());
                                paintedText = compact;
                                painted = layoutEngine.paintDetailed(g, paintedText, paintSlot,
                                        foreground, base);
                                renderWarnings.add("layout:compact@" + box.x + "," + box.y);
                            }
                        }
                    } finally {
                        g.setTransform(oldTransform);
                    }
                    fitted[i] = painted.fontSize();
                    if (painted.overflow()) {
                        renderWarnings.add("render:overflow@" + box.x + "," + box.y);
                    } else if (fitted[i] > 0 && fitted[i] <= slots[i].minFont() * 1.01f) {
                        renderWarnings.add("layout:tight@" + box.x + "," + box.y);
                    }
                    // 竖排扩框后块坐标同步扩宽，EditRenderService 才能按同一框重绘
                    Rectangle blockBox = slot.vertical() ? slot.bounds() : box;
                    blocks.add(new EditableBlock("b" + i, renderLines.get(i).getText(), paintedText,
                            blockBox.x, blockBox.y, blockBox.width, blockBox.height,
                            fitted[i] > 0 ? fitted[i] : slots[i].minFont(),
                            slots[i].capFont(), slots[i].minFont(), slots[i].maxLines(),
                            slots[i].alignment().name(),
                            foreground.getRGB() & 0xFFFFFF, true, slot.rotation()));
                } else {
                    drawFittedText(g, texts[i], box, foreground, base, fitted[i]);
                    // 旧路径（layout.v2 关闭）没有槽位，按单行框记录，重绘走同一套槽位规则
                    blocks.add(new EditableBlock("b" + i, renderLines.get(i).getText(), texts[i],
                            box.x, box.y, box.width, box.height,
                            fitted[i], fitted[i], Math.min(8f, fitted[i]), 1, "LEFT",
                            foreground.getRGB() & 0xFFFFFF, true));
                }
            }
        } finally {
            // Graphics2D 持有系统资源（字体、画笔），必须释放，尤其在并发请求下
            g.dispose();
        }
        return new EditableOutcome(work, baseImage, List.copyOf(blocks),
                List.copyOf(renderWarnings), skipCount, damage);
    }

    /**
     * 渲染行：合并语义单元拆出的原始视觉行 + 分配到该行的译文。
     *
     * <p>{@code unit} 指向原始合并单元，P1-4 用它把同一语义单元的连续视觉行
     * 合成一个擦除框；绘制仍逐行进行，保持框与字号不变。</p>
     */
    private record RenderRow(OcrLine line, String text, OcrLine unit) {
    }

    /**
     * 补全 OCR 漏检的相邻半行（2026-11-28，迷你无人机主图-4「油门/左右遥控杆」）。
     *
     * <p>现场：胶囊标签里的两行白字只被识别成一行（「遥控杆」），OCR 框只盖住
     * 第二行，第一行「油门/左右」原样留在擦除底图上。本方法在擦除阶段检测框的
     * 上下邻域：若紧邻框边的一段水平带内出现<b>连续多行</b>的高亮笔画（相对环带
     * 底色足够亮），判定为漏检的文字行，把擦除框向该方向扩展覆盖它。</p>
     *
     * <p>两道约束避开误伤原图装饰：</p>
     * <ol>
     *   <li>只处理暗底矮框（环带中位亮度低、框高 ≤ 90）——白底上的引导线、商品
     *       高光一律不碰；</li>
     *   <li>笔画必须构成连续 ≥ 4 行、每行占框宽 ≥ 40% 的带——单像素白色引导线、
     *       胶囊边框都不满足，不会被误扩。</li>
     * </ol>
     *
     * <p>最多向上下各扩 48px，且最终结果受图片边界约束。只改擦除框，不改绘制框，
     * 因此译文仍画在原来的行位置，视觉排版不受影响。</p>
     */
    /** 文本是否含 CJK 汉字（用于判定「空译文的中文行必须擦除」）。 */
    private boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    /**
     * 白字笔画的最低平均亮度（森宝详情-3 实测：真白字 188~253，
     * 飞机蒙皮/浅灰图片高光只有 137~153，阈值 185 可可靠区分）。
     * 低于此值的「高亮行」是图片纹理，不是漏检的文字行。
     */
    private static final int WHITE_INK_MIN_LUM = 185;

    /**
     * 高亮像素占探测行宽的上限。真白字行笔画之间必有暗底（实测占比 30~67%），
     * 而商品图的白色装饰边框线是整行纯白（100%）。超过此值判为装饰线而非文字。
     */
    private static final double WHITE_INK_MAX_RATIO = 0.75;

    private Rectangle expandToAdjacentStroke(BufferedImage src, Rectangle box, Rectangle bounds) {
        // 只处理矮框：胶囊标签/短行，避免影响大标题与商品主体
        if (box.height > 90 || box.width < 24) {
            return box;
        }
        int ringLum = ringMedianLuminance(src, box);
        // 暗底白字场景：环带要够暗；亮底直接跳过（引导线/白卡片不碰）
        if (ringLum >= 110) {
            return box;
        }
        int brightThreshold = ringLum + 55;

        int probeLeft = Math.max(bounds.x, box.x - 4);
        int probeRight = Math.min(bounds.x + bounds.width, box.x + box.width + 4);
        int probeWidth = probeRight - probeLeft;
        if (probeWidth < 20) {
            return box;
        }
        // 每行需要多少高亮像素才算「有笔画」（框宽的 40%），上限 75% 排除整行纯白装饰线
        int minBright = Math.max(4, (int) (probeWidth * 0.40));
        int maxBright = (int) (probeWidth * WHITE_INK_MAX_RATIO);

        int newY = box.y;
        int newBottom = box.y + box.height;
        int newX = box.x;
        int newRight = box.x + box.width;

        // 向上探测：框顶上方 48px 窗口内，统计「高亮行」分布。
        // 不要求严格连续：胶囊内两行字之间常有几像素行距，且胶囊上边框是一条
        // 更亮的横线（cnt 远大于字行），中间会出现 1~2 行空隙。只要窗口内
        // 高亮行足够多（≥6）且最远高亮行距框顶 ≤ 48px，就判为漏检的上一行。
        int upStart = Math.max(bounds.y, box.y - 48);
        int upFarthest = -1;
        int upBrightRows = 0;
        int upMinX = probeRight, upMaxX = probeLeft;
        for (int y = box.y - 1; y >= upStart; y--) {
            // 三判据：数量够 + 亮度够白 + 不是整行纯白线。仅靠数量会把浅灰商品
            // 图片高光或格子装饰白线误判成漏检白字行（森宝详情-3 实测）。
            int bright = brightCount(src, y, probeLeft, probeRight, brightThreshold);
            if (bright >= minBright && bright <= maxBright
                    && brightMeanLum(src, y, probeLeft, probeRight, brightThreshold) >= WHITE_INK_MIN_LUM) {
                upBrightRows++;
                upFarthest = y;   // 记录最远（最高）的高亮行
                // 顺带收集漏检行的横向范围，把擦除框对齐到整行宽度。
                // OCR 框常比胶囊窄（「遥控杆」框 x=53..150，胶囊 x=42..163），
                // 只按原框 x 扩会让胶囊两侧留下一圈未擦净的雾边。
                for (int x = probeLeft; x < probeRight; x++) {
                    int rgb = src.getRGB(x, y);
                    int lum = (299 * ((rgb >> 16) & 0xFF) + 587 * ((rgb >> 8) & 0xFF)
                            + 114 * (rgb & 0xFF)) / 1000;
                    if (lum >= brightThreshold) {
                        upMinX = Math.min(upMinX, x);
                        upMaxX = Math.max(upMaxX, x);
                    }
                }
            }
        }
        if (upBrightRows >= 6 && upFarthest >= 0) {
            newY = upFarthest - 2;   // 外扩 2px 吃掉抗锯齿边
            if (upMaxX > upMinX) {
                newX = Math.min(newX, upMinX - 3);
                newRight = Math.max(newRight, upMaxX + 3);
            }
        }

        // 向下探测：同样用窗口统计，避开字间行距
        int downEnd = Math.min(bounds.y + bounds.height, box.y + box.height + 48);
        int downFarthest = -1;
        int downBrightRows = 0;
        for (int y = box.y + box.height; y < downEnd; y++) {
            int bright = brightCount(src, y, probeLeft, probeRight, brightThreshold);
            if (bright >= minBright && bright <= maxBright
                    && brightMeanLum(src, y, probeLeft, probeRight, brightThreshold) >= WHITE_INK_MIN_LUM) {
                downBrightRows++;
                downFarthest = y;
            }
        }
        if (downBrightRows >= 6 && downFarthest >= 0) {
            newBottom = downFarthest + 3;
            int downMinX = probeRight, downMaxX = probeLeft;
            for (int y = box.y + box.height; y <= downFarthest; y++) {
                for (int x = probeLeft; x < probeRight; x++) {
                    int rgb = src.getRGB(x, y);
                    int lum = (299 * ((rgb >> 16) & 0xFF) + 587 * ((rgb >> 8) & 0xFF)
                            + 114 * (rgb & 0xFF)) / 1000;
                    if (lum >= brightThreshold) {
                        downMinX = Math.min(downMinX, x);
                        downMaxX = Math.max(downMaxX, x);
                    }
                }
            }
            if (downMaxX > downMinX) {
                newX = Math.min(newX, downMinX - 3);
                newRight = Math.max(newRight, downMaxX + 3);
            }
        }

        /*
         * 左右探测：补全「行首/行尾被 OCR 漏掉的字」（详情-26「平衡拼搭的难度…」
         * 只识别出后半句，行首「平衡」残留在底图上）。上下探测对此无效。
         * 逐列统计框高度范围内的白字像素：数量够 + 亮度够白 + 紧贴框边连续，
         * 才判为同一行的漏检字；遇到连续空列即停，避免吞进相邻文字框。
         */
        int probeTop = Math.max(bounds.y, box.y);
        int probeBottom = Math.min(bounds.y + bounds.height, box.y + box.height);
        int colMinInk = Math.max(3, (int) ((probeBottom - probeTop) * 0.30));
        int leftStop = Math.max(bounds.x, box.x - 60);
        int leftBlank = 0;
        int leftHits = 0;
        int leftFarthest = box.x;
        for (int x = box.x - 1; x >= leftStop; x--) {
            int ink = 0, whiteSum = 0;
            for (int y = probeTop; y < probeBottom; y++) {
                int rgb = src.getRGB(x, y);
                int l = (299 * ((rgb >> 16) & 0xFF) + 587 * ((rgb >> 8) & 0xFF)
                        + 114 * (rgb & 0xFF)) / 1000;
                if (l >= WHITE_INK_MIN_LUM) {
                    ink++;
                    whiteSum += l;
                }
            }
            if (ink >= colMinInk && whiteSum / ink >= WHITE_INK_MIN_LUM) {
                leftHits++;
                leftBlank = 0;
                leftFarthest = x;
            } else if (++leftBlank > 3) {
                break; // 连续空列，离开文字区
            }
        }
        if (leftHits > 0 && leftFarthest < box.x) {
            newX = Math.min(newX, leftFarthest - 2);
        }
        int rightStop = Math.min(bounds.x + bounds.width, box.x + box.width + 60);
        int rightBlank = 0;
        int rightHits = 0;
        int rightFarthest = box.x + box.width - 1;
        for (int x = box.x + box.width; x < rightStop; x++) {
            int ink = 0, whiteSum = 0;
            for (int y = probeTop; y < probeBottom; y++) {
                int rgb = src.getRGB(x, y);
                int l = (299 * ((rgb >> 16) & 0xFF) + 587 * ((rgb >> 8) & 0xFF)
                        + 114 * (rgb & 0xFF)) / 1000;
                if (l >= WHITE_INK_MIN_LUM) {
                    ink++;
                    whiteSum += l;
                }
            }
            if (ink >= colMinInk && whiteSum / ink >= WHITE_INK_MIN_LUM) {
                rightHits++;
                rightBlank = 0;
                rightFarthest = x;
            } else if (++rightBlank > 3) {
                break;
            }
        }
        if (rightHits > 0 && rightFarthest >= box.x + box.width) {
            newRight = Math.max(newRight, rightFarthest + 3);
        }

        if (newY == box.y && newBottom == box.y + box.height && newX == box.x
                && newRight == box.x + box.width) {
            return box;
        }
        Rectangle grown = new Rectangle(newX, newY, newRight - newX, newBottom - newY)
                .intersection(bounds);
        log.info("擦除框补全漏检半行：{} -> {}", box, grown);
        return grown;
    }

    /** 统计某一行水平区间内亮度超过阈值的像素数。 */
    private int brightCount(BufferedImage src, int y, int x0, int x1, int threshold) {
        int count = 0;
        for (int x = x0; x < x1; x++) {
            int rgb = src.getRGB(x, y);
            int lum = (299 * ((rgb >> 16) & 0xFF) + 587 * ((rgb >> 8) & 0xFF)
                    + 114 * (rgb & 0xFF)) / 1000;
            if (lum >= threshold) {
                count++;
            }
        }
        return count;
    }

    /**
     * 某行中达到 threshold 的像素的平均亮度。用于区分「白色文字笔画」与
     * 「浅灰图片高光」：前者接近纯白（>190），后者只有 130~160。
     */
    private int brightMeanLum(BufferedImage src, int y, int x0, int x1, int threshold) {
        long sum = 0;
        int count = 0;
        for (int x = x0; x < x1; x++) {
            int rgb = src.getRGB(x, y);
            int lum = (299 * ((rgb >> 16) & 0xFF) + 587 * ((rgb >> 8) & 0xFF)
                    + 114 * (rgb & 0xFF)) / 1000;
            if (lum >= threshold) {
                sum += lum;
                count++;
            }
        }
        return count == 0 ? 0 : (int) (sum / count);
    }

    /** 取框外左右环带（各 6px）的亮度中位数，作为局部底色估计。 */
    private int ringMedianLuminance(BufferedImage src, Rectangle box) {
        java.util.List<Integer> values = new java.util.ArrayList<>();
        int y0 = Math.max(0, box.y);
        int y1 = Math.min(src.getHeight(), box.y + box.height);
        for (int y = y0; y < y1; y += 2) {
            int[] xs = {box.x - 8, box.x - 5, box.x + box.width + 4, box.x + box.width + 7};
            for (int x : xs) {
                if (x < 0 || x >= src.getWidth()) {
                    continue;
                }
                int rgb = src.getRGB(x, y);
                values.add((299 * ((rgb >> 16) & 0xFF) + 587 * ((rgb >> 8) & 0xFF)
                        + 114 * (rgb & 0xFF)) / 1000);
            }
        }
        if (values.isEmpty()) {
            return 128;
        }
        values.sort(Integer::compareTo);
        return values.get(values.size() / 2);
    }

    /**
     * 把「多行合并的语义单元」还原成原始视觉行（layout.v2）。
     *
     * <p>合并只是为了把多行标题/短语作为一个整体送去翻译；绘制必须按原始行框
     * 与原始字号进行。这里按行带（同一视觉行）分组，再按各带的行容量比例
     * 把整段译文分配下去：某一行没分到译文时保留原像素，不擦不画。</p>
     *
     * <p>本方法只做「展开」，不做去重——擦除要覆盖全部原文框，去重只在绘制前进行。</p>
     *
     * @param lines        OCR 行（可能含合并结果）
     * @param translations 与 lines 一一对应的译文
     * @return 展开后的渲染行列表
     */
    private List<RenderRow> expandRows(List<OcrLine> lines, List<String> translations) {
        List<RenderRow> rows = new ArrayList<>();
        int size = Math.min(lines.size(), translations.size());
        for (int i = 0; i < size; i++) {
            OcrLine line = lines.get(i);
            String translated = translations.get(i);
            List<OcrLine> parts = line.getParts();
            /*
             * 2026-11-28：译文为空的行不再一律丢弃。中译英时模型原样吐回中文、
             * 被 validator 置空的行必须仍进入 eraseLines，否则中文原文会原样留在底图
             * （森宝详情-2/15 实测）。空译文在绘制阶段会自然跳过，不会画出东西。
             */
            boolean mustEraseBlank = (translated == null || translated.isBlank())
                    && containsCjk(line.getText());
            if (parts.size() < 2) {
                if ((translated != null && !translated.isBlank()) || mustEraseBlank) {
                    rows.add(new RenderRow(line, translated == null ? "" : translated, line));
                }
                continue;
            }
            List<List<OcrLine>> bands = groupVisualRows(parts);
            if (bands.size() < 2) {
                // 合并的是同一视觉行里的碎框：仍按一行绘制
                if ((translated != null && !translated.isBlank()) || mustEraseBlank) {
                    rows.add(new RenderRow(line, translated == null ? "" : translated, line));
                }
                continue;
            }
            if (mustEraseBlank) {
                // 合并的长段落未翻译被置空：没有译文可按行分配，整行作为一个擦除框
                // 交给 RefinedEraser；按 bands 拆开会因每段译文都是空而被全部跳过。
                rows.add(new RenderRow(line, "", line));
                continue;
            }
            List<Double> weights = new ArrayList<>(bands.size());
            for (List<OcrLine> band : bands) {
                /*
                 * 权重取「该行能装下几个汉字」而不是源文字符数：
                 * 短标题行（The Suspense）源文只有 12 字符，但框宽 724px、行高 69px
                 * 能放下 13 个汉字；按源长度只分到 24% 译文，渲染出来是「把一个小」。
                 * 字号 ≈ 行高 × 0.62（与 OcrRow 估计口径一致），故容量 = 框宽 / 字号。
                 */
                Rectangle bandBox = assembleRow(band).getBounds();
                weights.add(bandCapacity(bandBox));
            }
            List<String> segments = TextBudgetSplitter.split(translated == null ? "" : translated, weights);
            for (int b = 0; b < bands.size(); b++) {
                String segment = b < segments.size() ? segments.get(b) : "";
                if (segment.isBlank()) {
                    continue;
                }
                rows.add(new RenderRow(assembleRow(bands.get(b)), segment, line));
            }
        }
        return rows;
    }

    /**
     * 丢弃「被后面若干行拼出来的整句」（D 类重复绘制修复）。
     *
     * <p>典型现场是详情-2 马克杯：OCR 把 WORLD'S 切成独立一行，把 OKAYEST / PERSON
     * 另存为一个两行单元，翻译阶段两边都拿到整句「全世界最凑合的人」。绘制时前者按整句
     * 画出（小字两行），后者按两行切开画（大字），同一句话出现两遍。
     * 判据：某一行的译文，正好等于紧随其后 1~3 行译文的顺序拼接，且这些框在垂直方向连成一片
     * ——说明它只是同一短语的另一粒度切分，丢掉它，保留细粒度的那几行。</p>
     */
    private List<RenderRow> dropSupersededRows(List<RenderRow> rows) {
        boolean[] drop = new boolean[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            String text = rows.get(i).text();
            if (text == null || text.length() < 2) {
                continue;
            }
            Rectangle union = rows.get(i).line().getBounds();
            StringBuilder joined = new StringBuilder();
            int used = 0;
            for (int k = i + 1; k < rows.size() && used < 3 && !drop[i]; k++) {
                RenderRow next = rows.get(k);
                Rectangle nextBox = next.line().getBounds();
                // 阅读顺序里会夹杂右栏元素（详情-2 的「难忘的」就在两行中间），先跳过不同列的
                if (!horizontallyOverlaps(rows.get(i).line().getBounds(), nextBox)) {
                    continue;
                }
                if (used > 0 && !adjacentRows(union, nextBox)) {
                    break;
                }
                union = union.union(nextBox);
                joined.append(next.text());
                used++;
                if (joined.length() > text.length()) {
                    break;
                }
                if (joined.length() == text.length() && joined.toString().equals(text)) {
                    drop[i] = true;
                }
            }
        }
        List<RenderRow> out = new ArrayList<>(rows.size());
        for (int i = 0; i < rows.size(); i++) {
            if (!drop[i]) {
                out.add(rows.get(i));
            }
        }
        return out;
    }

    /**
     * 相邻行重复译文合并（D 类修复）。
     *
     * <p>同一短语被拆成两行识别时（详情-2 马克杯「WORLD'S」+「OKAYEST PERSON」），
     * 翻译模型会对两行都返回完整译文，绘制就把同一句话叠画两次。判据很窄：
     * 译文完全相同、源文不同、两框垂直相邻且水平重叠。命中时把这句话按两行容量
     * 重新切成两段分别落位，既消除重复，也不会在第二行的框里留一块空白。
     * 文中真正重复出现的相同词句（源文也相同）不受影响。</p>
     */
    private List<RenderRow> mergeDuplicateNeighbors(List<RenderRow> rows) {
        List<RenderRow> out = new ArrayList<>(rows.size());
        for (RenderRow row : rows) {
            /*
             * 按「空间相邻」而不是「列表顺序相邻」配对：同一短语的两行在阅读顺序里
             * 常被右栏元素隔开（详情-2 的 WORLD'S 与 OKAYEST PERSON 中间夹着 VS/Memorable），
             * 只看前一条会漏掉。
             */
            int hit = -1;
            for (int k = 0; k < out.size(); k++) {
                RenderRow prev = out.get(k);
                if (prev.text().equals(row.text())
                        && !normalizeSource(prev.line().getText()).equals(normalizeSource(row.line().getText()))
                        && adjacentRows(prev.line().getBounds(), row.line().getBounds())) {
                    hit = k;
                    break;
                }
            }
            if (hit < 0) {
                out.add(row);
                continue;
            }
            RenderRow prev = out.get(hit);
            // 同一句话两行平分（1:1）：两行本来就是同一短语的上下行，按框容量切会让
            // 「凑合」这类词被劈开；等分后字号各自适配，读起来自然。
            List<String> parts = TextBudgetSplitter.split(row.text(), List.of(1.0, 1.0));
            String first = parts.isEmpty() ? "" : parts.get(0);
            String second = parts.size() > 1 ? parts.get(1) : "";
            if (first.isBlank() || second.isBlank()) {
                out.set(hit, prev);          // 切不开时保留一行，避免把词劈成两半
            } else {
                out.set(hit, new RenderRow(prev.line(), first, prev.unit()));
                out.add(new RenderRow(row.line(), second, row.unit()));
            }
        }
        return out;
    }

    /** 行框能容纳的字数（字号按行高 × 0.62 估计，与 OcrRow 口径一致）。 */
    private double bandCapacity(Rectangle box) {
        return Math.max(1.0, box.width / Math.max(1.0, box.height * 0.62));
    }

    /** 源文归一化（只留字母数字与汉字），用于判断两行是否本来是同一段文字。 */
    private String normalizeSource(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (char ch : text.toCharArray()) {
            if (Character.isLetterOrDigit(ch)) {
                sb.append(Character.toLowerCase(ch));
            }
        }
        return sb.toString();
    }

    /** 两个框是否上下紧邻（水平有重叠、垂直间距小于较小行高）。 */
    private boolean adjacentRows(Rectangle a, Rectangle b) {
        if (!horizontallyOverlaps(a, b)) {
            return false;
        }
        int vGap = Math.max(0, Math.max(b.y - (a.y + a.height), a.y - (b.y + b.height)));
        return vGap <= Math.min(a.height, b.height);
    }

    /** 两个框水平方向是否有重叠。 */
    private boolean horizontallyOverlaps(Rectangle a, Rectangle b) {
        return Math.min(a.x + a.width, b.x + b.width) - Math.max(a.x, b.x) > 0;
    }

    /** 按同一视觉行分组（垂直中心接近的碎框归为一行）。 */
    private List<List<OcrLine>> groupVisualRows(List<OcrLine> parts) {
        List<OcrLine> sorted = new ArrayList<>(parts);
        sorted.sort(java.util.Comparator
                .comparingInt((OcrLine line) -> line.getBounds().y)
                .thenComparingInt(line -> line.getBounds().x));
        List<List<OcrLine>> bands = new ArrayList<>();
        for (OcrLine part : sorted) {
            List<OcrLine> band = bands.isEmpty() ? null : bands.get(bands.size() - 1);
            if (band != null
                    && sameVisualRow(band.get(band.size() - 1).getBounds(), part.getBounds())) {
                band.add(part);
            } else {
                List<OcrLine> created = new ArrayList<>();
                created.add(part);
                bands.add(created);
            }
        }
        return bands;
    }

    /** 两个框是否属于同一视觉行。 */
    private boolean sameVisualRow(Rectangle a, Rectangle b) {
        double minHeight = Math.min(a.height, b.height);
        double centerDiff = Math.abs(a.getCenterY() - b.getCenterY());
        return centerDiff <= Math.max(4, minHeight * 0.5);
    }

    /** 把同一视觉行的碎框拼回一行（文本按阅读顺序连接，框取并集）。 */
    private OcrLine assembleRow(List<OcrLine> band) {
        Rectangle union = null;
        String text = "";
        List<Rectangle> boxes = new ArrayList<>();
        float confidence = 1f;
        for (OcrLine part : band) {
            union = union == null ? part.getBounds() : union.union(part.getBounds());
            text = TextBudgetSplitter.join(text, part.getText());
            boxes.addAll(part.getWordBoxes());
            confidence = Math.min(confidence, part.getConfidence());
        }
        return new OcrLine(text, union == null ? new Rectangle() : union, boxes, confidence);
    }

    /**
     * 从擦除框中减去保护区（noop 行外接框），返回剩余子矩形集合。
     *
     * <p>矩形减法按上/下/左/右四块切割，最坏产生 4 个子矩形；对多个保护区逐个迭代。
     * 切割产物宽或高不足 4px 的碎片由调用方过滤。</p>
     */
    private static List<Rectangle> subtractProtected(Rectangle box, List<Rectangle> protectedBoxes) {
        if (box == null || protectedBoxes == null || protectedBoxes.isEmpty()) {
            return box == null ? List.of() : List.of(box);
        }
        List<Rectangle> current = new ArrayList<>();
        current.add(box);
        for (Rectangle hole : protectedBoxes) {
            List<Rectangle> next = new ArrayList<>();
            for (Rectangle r : current) {
                Rectangle inter = r.intersection(hole);
                if (inter.isEmpty() || inter.width <= 0 || inter.height <= 0) {
                    next.add(r);
                    continue;
                }
                // 上块
                if (inter.y > r.y) {
                    next.add(new Rectangle(r.x, r.y, r.width, inter.y - r.y));
                }
                // 下块
                int lowerY = inter.y + inter.height;
                if (lowerY < r.y + r.height) {
                    next.add(new Rectangle(r.x, lowerY, r.width, r.y + r.height - lowerY));
                }
                // 左块（限于交集的垂直范围内）
                int leftW = inter.x - r.x;
                if (leftW > 0) {
                    next.add(new Rectangle(r.x, inter.y, leftW, inter.height));
                }
                // 右块
                int rightX = inter.x + inter.width;
                if (rightX < r.x + r.width) {
                    next.add(new Rectangle(rightX, inter.y, r.x + r.width - rightX, inter.height));
                }
            }
            current = next;
            if (current.isEmpty()) {
                break;
            }
        }
        return current;
    }

    /**
     * 擦除原文：优先用 LaMa ONNX 修复，失败时回退到色块覆盖。
     *
     * <p>内存优化 P1-2：色块降级与残影回贴都直接作用在传入的<b>工作图</b>上
     * （调用前工作图刚从原图复制，像素与原图一致），不再各自整图复制一份。</p>
     *
     * @param work           工作图（内容 = 原图；色块擦除会直接修改它）
     * @param source         原图（LaMa 推理输入与残影回贴的像素来源，保持不变）
     * @param lines          OCR 文本行
     * @param imageBounds    图片边界
     * @param count          需要处理的行数
     * @param protectedBoxes noop 行保护区，擦除框与之相交的部分被扣除
     * @return 擦除结果（工作图本身或服务生成的新图）+ skip 标记 + 告警
     */
    /** P1-2：竖排标签左右 1.5×框宽内不得有其它文本块。 */
    private boolean isolatedVertical(Rectangle bounds, List<Rectangle> occupied, Rectangle selfBounds) {
        if (bounds == null) return false;
        int pad = Math.max(12, (int) (bounds.width * 1.5));
        Rectangle guard = new Rectangle(bounds.x - pad, bounds.y,
                bounds.width + pad * 2, bounds.height);
        for (Rectangle other : occupied) {
            if (other == selfBounds || (other != null && other.equals(selfBounds))) continue;
            if (other != null && guard.intersects(other)) return false;
        }
        return true;
    }

    /** P1-2：竖排纵向扩展不能越界、压到邻块，且扩展区域背景同色。 */
    private boolean verticalExpandSafe(Rectangle enlarged, Rectangle base, BufferedImage source,
                                       List<Rectangle> occupied, Rectangle selfBounds,
                                       Rectangle imageBounds) {
        if (enlarged == null || base == null || source == null) return false;
        Rectangle safe = enlarged.intersection(imageBounds);
        if (safe.height <= base.height || safe.y > base.y || safe.y + safe.height < base.y + base.height) {
            return false;
        }
        for (Rectangle other : occupied) {
            if (other == selfBounds || (other != null && other.equals(selfBounds))) continue;
            if (other != null && safe.intersects(other)) return false;
        }
        int topH = base.y - safe.y;
        int bottomY = base.y + base.height;
        int bottomH = safe.y + safe.height - bottomY;
        boolean topOk = topH < 4 || sameColorEnough(source, new Rectangle(safe.x, safe.y, safe.width, topH));
        boolean bottomOk = bottomH < 4
                || sameColorEnough(source, new Rectangle(safe.x, bottomY, safe.width, bottomH));
        return topOk && bottomOk;
    }

    /** P1-2：短词回退重绘前，把该区域恢复为擦除底图，避免叠上第一次的省略号。 */
    private void restoreRegion(BufferedImage work, BufferedImage base, Rectangle area) {
        if (work == null || base == null || area == null) return;
        int x0 = Math.max(0, area.x), y0 = Math.max(0, area.y);
        int x1 = Math.min(work.getWidth(), area.x + area.width);
        int y1 = Math.min(work.getHeight(), area.y + area.height);
        for (int y = y0; y < y1; y++) {
            for (int x = x0; x < x1; x++) {
                work.setRGB(x, y, base.getRGB(x, y));
            }
        }
    }

    /** P1-1：TITLE 或 capFont≥28 且不超过两行的块允许扩宽。 */
    private boolean eligibleTitleExpansion(OcrBlock block, TextSlot slot) {
        if (block == null || slot == null) return false;
        boolean bigShort = slot.capFont() >= 28f && block.rows().size() <= 2;
        return block.role() == BlockRole.TITLE || bigShort;
    }

    /**
     * P1-1：在不压邻块、扩宽区同色率达标的前提下，向左右各扩至多 0.6×原宽。
     *
     * <p>同色率按 32 级 RGB 量化后的主色桶占比估算；纯色/平滑渐变面板的主色桶占比
     * 会很高，照片纹理不会。任一侧不达标则该侧不扩，不影响另一侧。</p>
     */
    private Rectangle expandTitleBounds(Rectangle base, BufferedImage source,
                                        List<Rectangle> occupied, Rectangle selfBounds,
                                        Rectangle imageBounds) {
        if (base == null || base.width <= 0 || source == null) return null;
        int maxExpand = (int) Math.round(base.width * layoutProperties.getTitleExpandMaxRatio());
        if (maxExpand < 4) return null;
        int left = maxExpandableWidth(base, occupied, selfBounds, imageBounds, maxExpand, true);
        int right = maxExpandableWidth(base, occupied, selfBounds, imageBounds, maxExpand, false);
        if (left < 4 && right < 4) return null;
        Rectangle expanded = new Rectangle(base.x - left, base.y,
                base.width + left + right, base.height);
        // 扩宽区同色率双闸：左右分别检查，避免把照片纹理当平滑面板
        if (left >= 4 && !sameColorEnough(source,
                new Rectangle(base.x - left, base.y, left, base.height))) left = 0;
        if (right >= 4 && !sameColorEnough(source,
                new Rectangle(base.x + base.width, base.y, right, base.height))) right = 0;
        if (left < 4 && right < 4) return null;
        return new Rectangle(base.x - left, base.y, base.width + left + right, base.height);
    }

    /** 计算某一侧可扩宽的最大宽度：不越界、不与其它块相交。 */
    private int maxExpandableWidth(Rectangle base, List<Rectangle> occupied, Rectangle selfBounds,
                                   Rectangle imageBounds, int max, boolean leftSide) {
        int width = Math.max(0, Math.min(max,
                leftSide ? base.x - imageBounds.x
                         : imageBounds.x + imageBounds.width - (base.x + base.width)));
        if (width < 4) return 0;
        Rectangle band = leftSide
                ? new Rectangle(base.x - width, base.y, width, base.height)
                : new Rectangle(base.x + base.width, base.y, width, base.height);
        for (Rectangle other : occupied) {
            if (other == selfBounds || (other != null && other.equals(selfBounds))) continue;
            if (other != null && band.intersects(other)) return 0;
        }
        return width;
    }

    /** 区域内 32 级 RGB 量化主色桶占比是否达到标题扩宽阈值。 */
    private boolean sameColorEnough(BufferedImage image, Rectangle area) {
        int[] buckets = new int[8 * 8 * 8];
        int total = 0;
        int step = Math.max(1, Math.min(area.width, area.height) / 32);
        for (int y = area.y; y < area.y + area.height; y += step) {
            for (int x = area.x; x < area.x + area.width; x += step) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                buckets[(r >> 5) * 64 + (g >> 5) * 8 + (b >> 5)]++;
                total++;
            }
        }
        if (total == 0) return false;
        int max = 0;
        for (int count : buckets) max = Math.max(max, count);
        return max / (double) total >= layoutProperties.getTitleExpandMinSameColorRatio();
    }

    /**
     * 合并擦除 skip、零变更判定、损伤报告，得到与绘制行一一对应的最终 skip 数组。
     *
     * <p>擦除端按 eraseLines 下标标记 skip；绘制端使用 drawRows 下标。两者在
     * layout.v2 下可能不同，这里用 {@code OcrLine} 对象身份建立稳定映射；身份匹配
     * 失败时用框+文本兜底。damage issue 也按框重叠映射到绘制行。</p>
     */
    private boolean[] buildDrawSkip(List<OcrLine> eraseLines, List<OcrLine> renderLines,
                                    boolean[] eraseSkip, BufferedImage source,
                                    BufferedImage cleaned, DamageReport damage,
                                    Rectangle imageBounds, List<String> warnings) {
        boolean[] skip = new boolean[renderLines.size()];
        for (int i = 0; i < skip.length; i++) {
            OcrLine line = renderLines.get(i);
            int eraseIndex = findEraseIndex(eraseLines, line);
            if (eraseIndex >= 0 && eraseIndex < eraseSkip.length) {
                skip[i] = eraseSkip[eraseIndex];
            }
            // 零变更：原文仍在底图里。宁可保留中文，也不能叠译文。
            // 前提：原框确实有笔画——合成测试/无字图可能给出一张纯白底上的 OCR 框，
            // 那种情况本来就没有原文可擦，不能因为“像素没变”阻止译文绘制。
            Rectangle box = line.getBounds().intersection(imageBounds);
            if (!skip[i] && box.width >= 4 && box.height >= 4
                    && averageGradient(source, box) >= 10
                    && !pixelsChanged(source, cleaned, box)) {
                skip[i] = true;
                warnings.add("inpaint:skipped@" + box.x + "," + box.y + ":no-change");
            }
        }
        for (DamageReport.Issue issue : damage.issues()) {
            if (!gateIssue(issue)) continue;
            Rectangle issueBox = new Rectangle(issue.x(), issue.y(), issue.width(), issue.height());
            for (int i = 0; i < skip.length; i++) {
                if (skip[i]) continue;
                Rectangle box = renderLines.get(i).getBounds().intersection(imageBounds);
                double overlap = overlapRatio(issueBox, box);
                if (overlap >= 0.4) {
                    skip[i] = true;
                    warnings.add("inpaint:skipped@" + issue.x() + "," + issue.y());
                }
            }
        }
        return skip;
    }

    /** 仅做 eraseLines → renderLines 的 skip 映射（门禁关闭时的旧行为）。 */
    private boolean[] mapEraseSkipOnly(List<OcrLine> eraseLines, List<OcrLine> renderLines,
                                       boolean[] eraseSkip) {
        boolean[] skip = new boolean[renderLines.size()];
        for (int i = 0; i < skip.length; i++) {
            int eraseIndex = findEraseIndex(eraseLines, renderLines.get(i));
            if (eraseIndex >= 0 && eraseIndex < eraseSkip.length) {
                skip[i] = eraseSkip[eraseIndex];
            }
        }
        return skip;
    }

    /** 损伤 issue 是否达到「不绘制」门槛：residual≥0.6，patch/color≥0.8。 */
    private boolean gateIssue(DamageReport.Issue issue) {
        String type = issue.type();
        double severity = issue.severity();
        if ("residual".equals(type)) return severity >= 0.6;
        if ("patch".equals(type) || "color".equals(type)) return severity >= 0.8;
        return false;
    }

    /** 两个矩形交集占较小矩形的比例。 */
    private double overlapRatio(Rectangle a, Rectangle b) {
        Rectangle inter = a.intersection(b);
        if (inter.isEmpty() || inter.width <= 0 || inter.height <= 0) return 0;
        double smaller = Math.min((double) a.width * a.height, (double) b.width * b.height);
        return smaller <= 0 ? 0 : ((double) inter.width * inter.height) / smaller;
    }

    /** 在擦除行列表里定位绘制行（对象身份优先，框+文本兜底）。 */
    private int findEraseIndex(List<OcrLine> eraseLines, OcrLine renderLine) {
        for (int i = 0; i < eraseLines.size(); i++) {
            if (eraseLines.get(i) == renderLine) return i;
        }
        Rectangle rb = renderLine.getBounds();
        String rt = normalizeSource(renderLine.getText());
        for (int i = 0; i < eraseLines.size(); i++) {
            OcrLine e = eraseLines.get(i);
            if (e.getBounds().equals(rb) && normalizeSource(e.getText()).equals(rt)) return i;
        }
        return -1;
    }

    /** 框内是否出现超过阈值的像素变化（采样步长为 2，够判断“有没有擦”）。 */
    private boolean pixelsChanged(BufferedImage original, BufferedImage cleaned, Rectangle box) {
        int changed = 0;
        int samples = 0;
        for (int y = box.y; y < box.y + box.height; y += 2) {
            for (int x = box.x; x < box.x + box.width; x += 2) {
                samples++;
                int a = original.getRGB(x, y);
                int b = cleaned.getRGB(x, y);
                int diff = Math.abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF))
                        + Math.abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF))
                        + Math.abs((a & 0xFF) - (b & 0xFF));
                if (diff > 12) changed++;
            }
        }
        return samples > 0 && changed >= Math.max(2, samples * 0.01);
    }

    private EraseResult eraseText(BufferedImage work, BufferedImage source, List<OcrLine> lines,
                                  List<OcrLine> units, Rectangle imageBounds, int count,
                                  List<Rectangle> protectedBoxes) {
        List<Rectangle> boxes = new ArrayList<>();
        // 每个擦除框对应的绘制行集合；门禁失败时整组保留原文，避免同语义块部分绘制
        List<List<Integer>> boxRows = new ArrayList<>();
        boolean[] skip = new boolean[count];
        for (int i = 0; i < count; ) {
            List<Integer> group = new ArrayList<>();
            group.add(i);
            int cursor = i;
            /*
             * P1-4：同一语义单元的连续视觉行合并为一个擦除框。
             * 绘制端仍按原始行框逐行回填，不因合并擦除改变字号与位置。
             */
            while (cursor + 1 < count
                    && units.get(cursor + 1) == units.get(i)
                    && adjacentRows(lines.get(cursor).getBounds(), lines.get(cursor + 1).getBounds())) {
                cursor++;
                group.add(cursor);
            }
            i = cursor + 1;

            Rectangle box = null;
            for (int row : group) {
                Rectangle rowBox = lines.get(row).getBounds().intersection(imageBounds);
                box = box == null ? rowBox : box.union(rowBox);
            }
            if (box == null || box.width < 4 || box.height < 4) {
                continue;
            }
            /*
             * 擦除框外扩 6px：布局 v2 给出的行框是按字高收紧的，白字自带的
             * 深色投影/抗锯齿边缘会落在框外；只按笔画膨胀 mask 仍会留下黑字影
             * 或白色描边（迷你无人机主图-5 实测）。外扩只影响擦除，不影响绘制框。
             */
            box = new Rectangle(box.x - 6, box.y - 6, box.width + 12, box.height + 12)
                    .intersection(imageBounds);
            // 补全 OCR 漏检的半行：胶囊标签里「油门/左右遥控杆」常被识别成单行「遥控杆」，
            // 框只盖住第二行，第一行白字留在底图上。相邻高亮行检测只扩擦除框，不改绘制框。
            if (refineProperties.isMissedLineExpandEnabled()) {
                box = expandToAdjacentStroke(source, box, imageBounds);
            }
            // 第六批：从擦除框中减去 noop 保护区——OCR 把「货号/202273」两行检出成
            // 一个大框时，若不做减法，noop 行的原像素会被邻近行的整片平涂毁掉。
            List<Rectangle> pieces = subtractProtected(box, protectedBoxes);
            long remainArea = 0;
            for (Rectangle piece : pieces) {
                remainArea += (long) piece.width * piece.height;
            }
            long origArea = (long) box.width * box.height;
            if (origArea > 0 && remainArea * 10 < origArea * 3) {
                /*
                 * 减法后剩余不足 30%：擦除框主体本就是 noop 保护区。此时残留
                 * 的碎片擦不擦都会让门禁按残留/抹平误报——整框放弃擦除并标记 skip，
                 * 译文不回写，原像素完整保留（详情-11 实测）。
                 */
                for (int row : group) skip[row] = true;
                log.info("擦除框主体落在 noop 保护区，放弃擦除：{} @ {}",
                        lines.get(group.get(0)).getText(), box);
                continue;
            }
            for (Rectangle piece : pieces) {
                if (piece.width >= 4 && piece.height >= 4) {
                    boxes.add(piece);
                    boxRows.add(group);
                }
            }
        }
        if (boxes.isEmpty()) {
            // 工作图内容与原图一致，无需任何擦除动作
            return new EraseResult(work, skip, List.of(), List.of(), null);
        }

        /*
         * 擦除统一走 LaMa：不再按“复杂背景”筛选。
         * 纯色/近纯色背景也交给 LaMa 修复，只有模型不可用或推理失败时才降级为色块覆盖。
         */
        if (lamaInpaint.isAvailable()) {
            // 方案阶段1：门禁开启时走「先验收再画」，失败块保留原文并给出复核告警
            if (lamaProperties.isGate()) {
                try {
                    InpaintReport report = inpaintGate.erase(source, boxes);
                    boolean[] gateSkip = new boolean[count];
                    List<Integer> failedLines = new ArrayList<>();
                    for (int k = 0; k < boxRows.size(); k++) {
                        if (report.skip()[k]) {
                            for (int row : boxRows.get(k)) {
                                gateSkip[row] = true;
                                failedLines.add(row);
                            }
                        }
                    }
                    if (!failedLines.isEmpty()) {
                        log.info("擦除门禁：{} 个块保留原文不回写 {}",
                                failedLines.size(), report.needsReview().size());
                    }
                    return new EraseResult(report.image(), gateSkip, report.warnings(), boxes,
                            report.eraseMask());
                } catch (Exception e) {
                    log.warn("擦除门禁执行失败，回退到色块覆盖：{}", e.getMessage());
                }
            } else {
                try {
                    long start = System.currentTimeMillis();
                    // 优先走无损擦除（原生分辨率窗口 + 三路策略）；关闭时回退到旧的缩放版 LaMa
                    byte[] refineMask = refineProperties.isEnabled()
                            ? new byte[source.getWidth() * source.getHeight()] : null;
                    BufferedImage result = refineProperties.isEnabled()
                            ? refinedEraser.erase(source, boxes, 0, refineMask)
                            : lamaInpaint.inpaint(source, boxes);
                    log.info("文字擦除完成：{} 个区域，策略 {}，耗时 {}ms",
                            boxes.size(), refineProperties.isEnabled() ? "refine-v9" : "lama-bucket",
                            System.currentTimeMillis() - start);

                    // 残影质检门槛（A4-3）：出图前对每个擦除区域做纹理/亮度抽检并告警
                    qualityAuditor.audit(result, boxes, imageBounds);

                    // 残影回退（P0-05）：擦除后框内仍有明显笔画残留时，
                    // 宁可保留原文不翻译，也不留下「看得出被改过」的补丁。
                    // P1-2：直接把原图该区域贴回 result，不再整图复制一份 restored
                    for (int i = 0; i < count; i++) {
                        Rectangle box = lines.get(i).getBounds().intersection(imageBounds);
                        if (box.width < 4 || box.height < 4) {
                            continue;
                        }
                        if (hasResidualInk(source, result, box)) {
                            Graphics2D rg = result.createGraphics();
                            try {
                                // 把原图该区域贴回，保留原文字、不擦除
                                rg.drawImage(source,
                                        box.x, box.y, box.x + box.width, box.y + box.height,
                                        box.x, box.y, box.x + box.width, box.y + box.height, null);
                            } finally {
                                rg.dispose();
                            }
                            skip[i] = true;
                            log.info("擦除后残影明显，保留原文不回写译文：{}", box);
                        }
                    }
                    return new EraseResult(result, skip, List.of(), boxes, refineMask);
                } catch (Exception e) {
                    log.warn("LaMa 擦除失败，回退到色块覆盖：{}", e.getMessage());
                }
            }
        }

        // 降级方案：用邻域中位色填充每个文本框（直接作用在工作图上）
        Graphics2D g = work.createGraphics();
        try {
            for (Rectangle box : boxes) {
                Color bg = sampleBackground(work, box);
                g.setColor(bg);
                g.fillRect(box.x, box.y, box.width, box.height);
            }
        } finally {
            g.dispose();
        }
        return new EraseResult(work, skip, List.of(), boxes, null);
    }

    /** 擦除结果：处理后的图 + 每行是否「残影不可接受、已恢复原文」+ 门禁告警 + 实际擦除框。 */
    private record EraseResult(BufferedImage image, boolean[] skip, List<String> warnings,
                               List<Rectangle> boxes, byte[] eraseMask) {
    }

    /**
     * 判断擦除后框内是否仍残留明显笔画。
     *
     * <p>判据：擦除前框内梯度能量说明有文字（&gt;22），擦除后仍保留 70% 以上，
     * 说明文字没有被真正抹掉。纹理背景本身梯度低，不会触发该判据。</p>
     */
    private boolean hasResidualInk(BufferedImage original, BufferedImage cleaned, Rectangle box) {
        double before = averageGradient(original, box);
        double after = averageGradient(cleaned, box);
        return before >= 22 && after >= before * 0.7;
    }

    /** 框内平均灰度梯度（水平 + 垂直），用于粗糙判断「还有没有笔画」。 */
    private double averageGradient(BufferedImage image, Rectangle box) {
        Rectangle area = box.intersection(new Rectangle(0, 0, image.getWidth(), image.getHeight()));
        if (area.width < 3 || area.height < 3) {
            return 0;
        }
        int step = Math.max(2, Math.min(area.width, area.height) / 24);
        double sum = 0;
        int count = 0;
        // P2-1：整行批量读取（每采样行 3 次行读取代替逐像素 getRGB）
        int[] up = new int[area.width];
        int[] mid = new int[area.width];
        int[] down = new int[area.width];
        for (int y = area.y + 1; y < area.y + area.height - 1; y += step) {
            image.getRGB(area.x, y - 1, area.width, 1, up, 0, area.width);
            image.getRGB(area.x, y, area.width, 1, mid, 0, area.width);
            image.getRGB(area.x, y + 1, area.width, 1, down, 0, area.width);
            for (int x = 1; x < area.width - 1; x += step) {
                int l = grayOf(mid[x - 1]);
                int r = grayOf(mid[x + 1]);
                int u = grayOf(up[x]);
                int d = grayOf(down[x]);
                sum += Math.abs(r - l) + Math.abs(d - u);
                count++;
            }
        }
        return count == 0 ? 0 : sum / count;
    }

    private int grayOf(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }

    /** 复制图片，避免修改原图对象。 */
    private BufferedImage copyImage(BufferedImage source) {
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

    /**
     * 采样文本框周围邻域的像素，取各通道的中位色作为覆盖底色。
     *
     * <p><b>为什么取中位色而不是平均色：</b>文本框边缘偶尔会蹭到几个笔画像素，
     * 平均值会被这些暗色像素拉偏，而中位数对少量离群值不敏感，
     * 得到的底色更接近真实背景。</p>
     *
     * <p>采样点取自框的上下左右各一圈（向外扩 3 像素），每隔 3 像素取一个点，
     * 兼顾速度与代表性；若框紧贴图片边缘导致邻域采样点全部越界，
     * 则退化为取框自身的两个角点，再不行就用白色兜底。</p>
     *
     * <p>内存优化 P2-1/P2-2：像素用整行/整列批量读取；通道中位数用
     * {@code int[256]} 计数直方图直接求取，替代逐样本装箱 {@code int[]} +
     * {@code Integer} 排序。</p>
     *
     * @param image 原图
     * @param box   文本框
     * @return 采样得到的中位色
     */
    private Color sampleBackground(BufferedImage image, Rectangle box) {
        int[] histR = new int[256];
        int[] histG = new int[256];
        int[] histB = new int[256];
        int step = 3;
        int top = box.y - 3;
        int bottom = box.y + box.height + 2;
        int left = box.x - 3;
        int right = box.x + box.width + 2;

        // 沿框的上边和下边水平采样（整行读取，越界行自动跳过）
        int count = sampleRow(image, box.x, box.width, top, step, histR, histG, histB)
                + sampleRow(image, box.x, box.width, bottom, step, histR, histG, histB);
        // 沿框的左边和右边垂直采样（整列读取）
        count += sampleColumn(image, left, box.y, box.height, step, histR, histG, histB)
                + sampleColumn(image, right, box.y, box.height, step, histR, histG, histB);
        // 兜底 1：邻域全越界时取框自身的两个角
        if (count == 0) {
            count = addPixel(image, box.x, box.y, histR, histG, histB)
                    + addPixel(image, box.x + box.width - 1, box.y + box.height - 1,
                    histR, histG, histB);
        }
        // 兜底 2：仍无样本（极端情况）就用白色
        if (count == 0) {
            return Color.WHITE;
        }
        return new Color(medianOf(histR, count), medianOf(histG, count), medianOf(histB, count));
    }

    /** 在一条水平带上按步长采样并计入直方图；越界返回 0。 */
    private int sampleRow(BufferedImage image, int boxX, int boxWidth, int y, int step,
                          int[] histR, int[] histG, int[] histB) {
        if (y < 0 || y >= image.getHeight()) {
            return 0;
        }
        int x0 = Math.max(0, boxX);
        int x1 = Math.min(image.getWidth(), boxX + boxWidth);
        int width = x1 - x0;
        if (width <= 0) {
            return 0;
        }
        int[] row = new int[width];
        image.getRGB(x0, y, width, 1, row, 0, width);
        int count = 0;
        for (int x = 0; x < width; x += step) {
            count += addPixelValue(row[x], histR, histG, histB);
        }
        return count;
    }

    /** 在一条垂直带上按步长采样并计入直方图；越界返回 0。 */
    private int sampleColumn(BufferedImage image, int x, int boxY, int boxHeight, int step,
                             int[] histR, int[] histG, int[] histB) {
        if (x < 0 || x >= image.getWidth()) {
            return 0;
        }
        int y0 = Math.max(0, boxY);
        int y1 = Math.min(image.getHeight(), boxY + boxHeight);
        int height = y1 - y0;
        if (height <= 0) {
            return 0;
        }
        int[] col = new int[height];
        image.getRGB(x, y0, 1, height, col, 0, 1);
        int count = 0;
        for (int y = 0; y < height; y += step) {
            count += addPixelValue(col[y], histR, histG, histB);
        }
        return count;
    }

    /** 读取指定坐标的像素并计入三通道直方图；越界返回 0。 */
    private int addPixel(BufferedImage image, int x, int y,
                         int[] histR, int[] histG, int[] histB) {
        if (x < 0 || y < 0 || x >= image.getWidth() || y >= image.getHeight()) {
            return 0;
        }
        return addPixelValue(image.getRGB(x, y), histR, histG, histB);
    }

    /** 把一个 RGB 像素计入三通道直方图。 */
    private int addPixelValue(int rgb, int[] histR, int[] histG, int[] histB) {
        histR[(rgb >> 16) & 0xFF]++;
        histG[(rgb >> 8) & 0xFF]++;
        histB[rgb & 0xFF]++;
        return 1;
    }

    /** 从计数直方图取中位数（总样本数 count）。 */
    private int medianOf(int[] histogram, int count) {
        int half = count / 2;
        int seen = 0;
        for (int value = 0; value < 256; value++) {
            seen += histogram[value];
            if (seen > half) {
                return value;
            }
        }
        return 128;
    }

    /**
     * 按人眼感知公式计算颜色亮度（灰度值）。
     *
     * <p>系数 0.299/0.587/0.114 来自 ITU-R BT.601 标准，
     * 比简单算术平均更符合人眼对绿色更敏感的特性。</p>
     *
     * @param color 待计算的颜色
     * @return 亮度值，范围 0（全黑）~ 255（全白）
     */
    private double luminance(Color color) {
        return 0.299 * color.getRed() + 0.587 * color.getGreen() + 0.114 * color.getBlue();
    }

    /**
     * 在给定矩形内自适应地绘制译文。
     *
     * <p><b>字号搜索策略：</b>从「框高的 95%」开始，以 0.5 像素为步长逐步缩小，
     * 每次都用 {@link FontMetrics} 实测换行后的总宽高；
     * 一旦宽高都能塞进框内就停止。这样长译文会自动变小、短译文保持较大字号，
     * 视觉上更自然。最小字号 8，防止无限缩小到看不清。</p>
     *
     * <p>绘制时按行高垂直居中，横坐标留出 3 像素内边距。</p>
     *
     * @param g         画笔
     * @param text      译文
     * @param box       目标矩形
     * @param fg        文字颜色
     * @param targetLang 目标语言，用于选字体
     */
    private void drawFittedText(Graphics2D g, String text, Rectangle box, Color fg,
                                Font base, float fontSize) {
        // 左右各留 3 像素内边距，避免文字贴着擦除边缘
        int maxWidth = Math.max(4, box.width - 6);
        Font font = base.deriveFont(Math.max(5f, fontSize));
        FontMetrics fm = g.getFontMetrics(font);
        List<String> lines = wrap(text, fm, maxWidth);
        int blockHeight = lines.size() * fm.getHeight();
        int blockWidth = lines.stream().mapToInt(fm::stringWidth).max().orElse(1);

        /*
         * 超长译文最终兜底：字号已缩到下限仍超出宽度时，做水平方向压缩，
         * 保证「不溢出到相邻元素、不压字」。只在必要时启用，正常译文不受影响。
         */
        double xScale = blockWidth > maxWidth ? (double) maxWidth / blockWidth : 1.0;

        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setFont(font);
            g2.setColor(fg);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            if (xScale < 1.0) {
                g2.translate(box.x + 3, 0);
                g2.scale(xScale, 1.0);
                g2.translate(-(box.x + 3), 0);
            }
            // 垂直居中：框高减去文字总高后平分，再加基线偏移（ascent 是基线到顶部的距离）
            int baseline = box.y + Math.max(0, (box.height - blockHeight) / 2) + fm.getAscent();
            for (int i = 0; i < lines.size(); i++) {
                g2.drawString(lines.get(i), box.x + 3, baseline + i * fm.getHeight());
            }
        } finally {
            g2.dispose();
        }
    }

    /**
     * 计算能让译文完整放进文本框的最大字号（P0-04 超长译文收敛）。
     *
     * <p>内存优化 P2-2：把「从框高 95% 起以 0.5px 线性递减」改为二分查找
     * （约 6 次 deriveFont + 排版，替代原来一个框几十次）。字号越小排版结果
     * 越小，可行性单调，二分收敛安全；结果对齐 0.5px 粒度保持与旧实现
     * 一致的视觉节奏。低于下限仍放不下时由 {@link #drawFittedText} 水平压缩兜底。</p>
     */
    private float fitFontSize(Graphics2D g, String text, Rectangle box, Font base) {
        int maxWidth = Math.max(4, box.width - 6);
        float low = 5f;
        float high = Math.max(9f, box.height * 0.95f);
        float best = 5f;
        while (high - low > 0.5f) {
            float mid = (low + high) / 2f;
            if (fitsAtSize(g, text, box, base, mid, maxWidth)) {
                best = mid;
                low = mid;
            } else {
                high = mid;
            }
        }
        return Math.max(5f, Math.round(best * 2f) / 2f);
    }

    /** 判断给定字号下折行后的总高与最宽行能否放进框内。 */
    private boolean fitsAtSize(Graphics2D g, String text, Rectangle box, Font base,
                               float size, int maxWidth) {
        FontMetrics fm = g.getFontMetrics(base.deriveFont(size));
        List<String> wrapped = wrap(text, fm, maxWidth);
        int height = wrapped.size() * fm.getHeight();
        int width = wrapped.stream().mapToInt(fm::stringWidth).max().orElse(0);
        return height <= box.height + 2 && width <= maxWidth;
    }

    /**
     * 同一视觉行的元素统一字号（P0-04 同排字号一致）。
     *
     * <p>把垂直中心接近、高度接近的框视为一组（如三个胶囊标签），
     * 组内取最小适配字号，保证同排视觉一致。</p>
     */
    private void unifyRowFontSizes(float[] sizes, Rectangle[] boxes) {
        for (int i = 0; i < sizes.length; i++) {
            if (sizes[i] <= 0 || boxes[i] == null) {
                continue;
            }
            for (int j = i + 1; j < sizes.length; j++) {
                if (sizes[j] <= 0 || boxes[j] == null) {
                    continue;
                }
                Rectangle a = boxes[i];
                Rectangle b = boxes[j];
                double maxH = Math.max(a.height, b.height);
                if (Math.abs(a.height - b.height) > 0.3 * maxH) {
                    continue;
                }
                double centerDiff = Math.abs((a.y + a.height / 2.0) - (b.y + b.height / 2.0));
                if (centerDiff > 0.35 * maxH) {
                    continue;
                }
                float common = Math.min(sizes[i], sizes[j]);
                sizes[i] = common;
                sizes[j] = common;
            }
        }
    }

    /**
     * 清洗译文，去掉无法渲染的字符（P0-04 消除黑色矩形伪影）。
     *
     * <p>控制字符、代理对（emoji）、私有区字符在 AWT 字体里会渲染成方块，
     * 表现为文字旁边的黑色矩形。这里统一剔除，只保留可正常显示的字形。</p>
     */
    private String sanitizeText(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (char ch : text.toCharArray()) {
            if (ch == '\n' || ch == '\r' || ch == '\t') {
                sb.append(' ');
                continue;
            }
            if (ch < 0x20) {
                continue;
            }
            // 代理对（emoji 等）与私有区字符：AWT 无法保证有字形，直接丢弃
            if (Character.isSurrogate(ch) || (ch >= 0xE000 && ch <= 0xF8FF) || ch >= 0x1F000) {
                continue;
            }
            sb.append(ch);
        }
        return sb.toString().replaceAll("\\s{2,}", " ").trim();
    }

    /**
     * 把文本按最大宽度折行。
     *
     * <p><b>中英文分行策略不同：</b></p>
     * <ul>
     *   <li>中文等 CJK 文字没有空格分词，按字符逐个累加宽度，超了就换行；</li>
     *   <li>英文按空白切词，尽量不打断单词；若单个词就超过框宽，则整词放在一行
     *       （此时由外层字号缩小逻辑继续处理）。</li>
     * </ul>
     * <p>通过检测是否存在 U+2E80~U+9FFF 区间的字符来判断是否含 CJK。</p>
     *
     * @param text     原文
     * @param fm       当前字体的度量信息
     * @param maxWidth 每行允许的最大像素宽度
     * @return 折行后的字符串列表
     */
    private List<String> wrap(String text, FontMetrics fm, int maxWidth) {
        String value = text.strip();
        // 一整行就能放下时无需折行，走快路径
        if (fm.stringWidth(value) <= maxWidth) {
            return List.of(value);
        }
        List<String> result = new ArrayList<>();
        boolean cjk = value.chars().anyMatch(c -> c >= 0x2E80 && c <= 0x9FFF);
        if (cjk) {
            // 中文：逐字符累加。P2-2：用 charWidth 累加宽度，避免每加一个字
            // 都 line.toString() + ch 建新串（O(n²) 分配），只在断行时 toString()
            StringBuilder line = new StringBuilder();
            int width = 0;
            for (char ch : value.toCharArray()) {
                int charWidth = fm.charWidth(ch);
                if (width + charWidth > maxWidth && line.length() > 0) {
                    result.add(line.toString());
                    line.setLength(0);
                    width = 0;
                }
                line.append(ch);
                width += charWidth;
            }
            if (line.length() > 0) {
                result.add(line.toString());
            }
        } else {
            // 英文：按空格分词，保持单词完整
            StringBuilder line = new StringBuilder();
            for (String word : value.split("\\s+")) {
                String candidate = line.isEmpty() ? word : line + " " + word;
                if (fm.stringWidth(candidate) > maxWidth && !line.isEmpty()) {
                    result.add(line.toString());
                    line.setLength(0);
                    line.append(word);
                } else {
                    // StringBuilder 没有 set(String)，只能清空后追加
                    line.setLength(0);
                    line.append(candidate);
                }
            }
            if (!line.isEmpty()) {
                result.add(line.toString());
            }
        }
        return result.isEmpty() ? List.of(value) : result;
    }

    /**
     * 根据目标语言选择能正确显示该文字的字体。
     *
     * <p>中文/日文/韩文用 {@code Microsoft YaHei}（Windows 系统自带，覆盖 CJK 字形）；
     * 其他语言用 {@code Arial}。如果换成 Linux 服务器部署，需要改为系统中已安装的
     * CJK 字体（如 Noto Sans CJK SC），否则会显示成方块。</p>
     *
     * @param targetLang 目标语言代码
     * @return AWT Font 对象（这里给定 12 磅只是基准值，实际大小由 deriveFont 覆盖）
     */
    private Font chooseFont(String targetLang) {
        String code = targetLang == null ? "" : targetLang.toLowerCase();
        if (code.startsWith("zh") || code.startsWith("ja") || code.startsWith("ko")) {
            return new Font("Microsoft YaHei", Font.PLAIN, 12);
        }
        return new Font("Arial", Font.PLAIN, 12);
    }

    /**
     * 对外暴露字体选择，供可编辑重绘复用。
     *
     * <p>重绘必须与首次渲染用同一字体，否则同一个块改一个字都会换字形。</p>
     *
     * @param targetLang 目标语言代码
     * @return 基准字体（12 磅占位，实际字号由排版决定）
     */
    public Font fontFor(String targetLang) {
        return chooseFont(targetLang);
    }
}
