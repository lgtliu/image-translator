package com.example.demo.service;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.LayoutProperties;
import com.example.demo.edit.EditableBlock;
import com.example.demo.inpaint.InpaintGate;
import com.example.demo.inpaint.InpaintReport;
import com.example.demo.inpaint.RefinedEraser;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.OcrBlock;
import com.example.demo.layout.OcrRow;
import com.example.demo.layout.TextBudgetSplitter;
import com.example.demo.layout.TextSlot;
import com.example.demo.model.OcrLine;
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
 * <p><b>文字擦除有两种方案：</b></p>
 * <ol>
 *   <li>首选 {@link LamaInpaintService}：LaMa ONNX 图像修复，能自然补全复杂背景；</li>
 *   <li>降级：采样背景色 + 色块覆盖，对纯色/简单背景足够，且完全不依赖模型。</li>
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

    public ImageRenderService(LamaInpaintService lamaInpaint, InpaintQualityAuditor qualityAuditor,
                              InpaintGate inpaintGate, LamaProperties lamaProperties,
                              LayoutEngine layoutEngine, LayoutProperties layoutProperties,
                              RefinedEraser refinedEraser,
                              com.example.demo.config.RefineProperties refineProperties) {
        this.lamaInpaint = lamaInpaint;
        this.qualityAuditor = qualityAuditor;
        this.inpaintGate = inpaintGate;
        this.lamaProperties = lamaProperties;
        this.layoutEngine = layoutEngine;
        this.layoutProperties = layoutProperties;
        this.refinedEraser = refinedEraser;
        this.refineProperties = refineProperties;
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
     */
    public record RenderOutcome(BufferedImage image, List<String> warnings, int skipCount) {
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
     */
    public record EditableOutcome(BufferedImage image, BufferedImage base,
                                  List<EditableBlock> blocks, List<String> warnings,
                                  int skipCount) {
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
        return new RenderOutcome(outcome.image(), outcome.warnings(), outcome.skipCount());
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
        if (layoutEngine.enabled() && count > 0) {
            List<RenderRow> expanded = expandRows(lines, translations);
            List<RenderRow> drawRows = mergeDuplicateNeighbors(dropSupersededRows(expanded));
            eraseLines = new ArrayList<>(expanded.size());
            for (RenderRow row : expanded) {
                eraseLines.add(row.line());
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
        EraseResult erased = eraseText(work, source, eraseLines, imageBounds, eraseLines.size());
        int skipCount = 0;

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
                // 过小的框通常是噪声识别结果；残影回退的框保留原文，不绘制译文
                if (box.width < 4 || box.height < 4 || erased.skip()[i]) {
                    if (erased.skip()[i]) {
                        skipCount++;
                    }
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
                    if (texts[i] != null && !texts[i].isBlank() && !erased.skip()[i]) {
                        validLines.add(renderLines.get(i));
                        validIndexes.add(i);
                    }
                }
                for (LayoutEngine.BlockGroup group : layoutEngine.group(validLines, imageBounds.height)) {
                    OcrBlock block = group.block();
                    List<Integer> lineIdx = group.lineIndexes();
                    for (int k = 0; k < lineIdx.size(); k++) {
                        OcrRow row = block.rows().get(k);
                        slots[validIndexes.get(lineIdx.get(k))] =
                                layoutEngine.slot(row, block, imageBounds);
                    }
                }
            } else {
                unifyRowFontSizes(fitted, boxes);
            }

            // 第三遍：绘制，同时记录每块的绘制参数（可编辑重绘据此复现同一张图）
            for (int i = 0; i < count; i++) {
                if (texts[i] == null || texts[i].isBlank() || erased.skip()[i]) {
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
                    // v2：槽位绘制（clip 保护 + 无水平压缩 + 字形校验 + 省略号兜底）
                    fitted[i] = layoutEngine.paint(g, texts[i], slots[i], foreground, base);
                    blocks.add(new EditableBlock("b" + i, renderLines.get(i).getText(), texts[i],
                            box.x, box.y, box.width, box.height,
                            fitted[i] > 0 ? fitted[i] : slots[i].minFont(),
                            slots[i].capFont(), slots[i].minFont(), slots[i].maxLines(),
                            slots[i].alignment().name(),
                            foreground.getRGB() & 0xFFFFFF, true));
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
                erased.warnings(), skipCount);
    }

    /** 渲染行：合并语义单元拆出的原始视觉行 + 分配到该行的译文。 */
    private record RenderRow(OcrLine line, String text) {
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
            if (parts.size() < 2) {
                if (translated != null && !translated.isBlank()) {
                    rows.add(new RenderRow(line, translated));
                }
                continue;
            }
            List<List<OcrLine>> bands = groupVisualRows(parts);
            if (bands.size() < 2) {
                // 合并的是同一视觉行里的碎框：仍按一行绘制
                if (translated != null && !translated.isBlank()) {
                    rows.add(new RenderRow(line, translated));
                }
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
                rows.add(new RenderRow(assembleRow(bands.get(b)), segment));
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
                out.set(hit, new RenderRow(prev.line(), first));
                out.add(new RenderRow(row.line(), second));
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
     * 擦除原文：优先用 LaMa ONNX 修复，失败时回退到色块覆盖。
     *
     * <p>内存优化 P1-2：色块降级与残影回贴都直接作用在传入的<b>工作图</b>上
     * （调用前工作图刚从原图复制，像素与原图一致），不再各自整图复制一份。</p>
     *
     * @param work        工作图（内容 = 原图；色块擦除会直接修改它）
     * @param source      原图（LaMa 推理输入与残影回贴的像素来源，保持不变）
     * @param lines       OCR 文本行
     * @param imageBounds 图片边界
     * @param count       需要处理的行数
     * @return 擦除结果（工作图本身或服务生成的新图）+ skip 标记 + 告警
     */
    private EraseResult eraseText(BufferedImage work, BufferedImage source, List<OcrLine> lines,
                                  Rectangle imageBounds, int count) {
        List<Rectangle> boxes = new ArrayList<>();
        // 记录每个有效框对应的行号，保证门禁的 skip 标记能与渲染循环的行索引对齐
        List<Integer> lineIndexes = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Rectangle box = lines.get(i).getBounds().intersection(imageBounds);
            if (box.width >= 4 && box.height >= 4) {
                boxes.add(box);
                lineIndexes.add(i);
            }
        }
        boolean[] skip = new boolean[count];
        if (boxes.isEmpty()) {
            // 工作图内容与原图一致，无需任何擦除动作
            return new EraseResult(work, skip, List.of());
        }

        /*
         * 背景复杂度自适应：
         * 纯色/近纯色背景（白底截图等）用色块覆盖反而更干净——LaMa 在整块空白
         * mask 上会"脑补"出虚线伪影；只有复杂纹理背景才需要 LaMa 的图像修复。
         */
        boolean complexBackground = boxes.stream().anyMatch(box -> isComplexBackground(source, box));
        if (complexBackground && lamaInpaint.isAvailable()) {
            // 方案阶段1：门禁开启时走「先验收再画」，失败块保留原文并给出复核告警
            if (lamaProperties.isGate()) {
                try {
                    InpaintReport report = inpaintGate.erase(source, boxes);
                    boolean[] gateSkip = new boolean[count];
                    List<Integer> failedLines = new ArrayList<>();
                    for (int k = 0; k < lineIndexes.size(); k++) {
                        if (report.skip()[k]) {
                            gateSkip[lineIndexes.get(k)] = true;
                            failedLines.add(lineIndexes.get(k));
                        }
                    }
                    if (!failedLines.isEmpty()) {
                        log.info("擦除门禁：{} 个块保留原文不回写 {}",
                                failedLines.size(), report.needsReview().size());
                    }
                    return new EraseResult(report.image(), gateSkip, report.warnings());
                } catch (Exception e) {
                    log.warn("擦除门禁执行失败，回退到色块覆盖：{}", e.getMessage());
                }
            } else {
                try {
                    long start = System.currentTimeMillis();
                    // 优先走无损擦除（原生分辨率窗口 + 三路策略）；关闭时回退到旧的缩放版 LaMa
                    BufferedImage result = refineProperties.isEnabled()
                            ? refinedEraser.erase(source, boxes)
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
                    return new EraseResult(result, skip, List.of());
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
        return new EraseResult(work, skip, List.of());
    }

    /** 擦除结果：处理后的图 + 每个文本行是否「残影不可接受、已恢复原文」+ 门禁告警。 */
    private record EraseResult(BufferedImage image, boolean[] skip, List<String> warnings) {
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

    /**
     * 判断文本框周围背景是否复杂（有纹理/渐变/图案）。
     *
     * <p>做法：在框的上方取一条带状区域，统计灰度标准差。
     * 纯色背景标准差接近 0；照片、渐变或图案背景标准差较大。
     * 只有复杂背景才值得用 LaMa，否则色块覆盖更干净也更快。</p>
     *
     * @param image 原图
     * @param box   文本框
     * @return true 表示背景纹理复杂
     */
    private boolean isComplexBackground(BufferedImage image, Rectangle box) {
        // 在框的下方采样（上方常紧贴图片顶部，样本不足）
        int y0 = Math.min(image.getHeight() - 1, box.y + box.height + 2);
        int y1 = Math.min(image.getHeight(), y0 + 16);
        int x0 = Math.max(0, box.x);
        int x1 = Math.min(image.getWidth(), box.x + box.width);
        int width = x1 - x0;
        if (width <= 0 || y1 <= y0) {
            return false;
        }

        long sum = 0;
        long sumSq = 0;
        int count = 0;
        int min = 255;
        int max = 0;
        // P2-1：整行批量读取
        int[] row = new int[width];
        for (int y = y0; y < y1; y += 2) {
            image.getRGB(x0, y, width, 1, row, 0, width);
            for (int x = 0; x < width; x += 2) {
                int gray = grayOf(row[x]);
                sum += gray;
                sumSq += (long) gray * gray;
                min = Math.min(min, gray);
                max = Math.max(max, gray);
                count++;
            }
        }
        if (count < 4) {
            return false;
        }
        double mean = (double) sum / count;
        double variance = (double) sumSq / count - mean * mean;
        double stdDev = Math.sqrt(Math.max(0, variance));
        // 两个判据之一成立即视为复杂背景：
        // 1) 标准差 > 8（明显纹理/图案）
        // 2) 灰度跨度 > 25（渐变背景，局部标准差小但整体变化大）
        return stdDev > 8 || (max - min) > 25;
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
