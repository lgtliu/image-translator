package com.example.demo.service;

import com.example.demo.config.PpOcrProperties;
import com.example.demo.model.OcrDetection;
import com.example.demo.model.OcrLine;
import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import jakarta.annotation.PostConstruct;
import net.dreamlu.mica.ai.ppocr.config.PPOcrV6Config;
import net.dreamlu.mica.ai.ppocr.engine.PPOcrV6Engine;
import net.dreamlu.mica.ai.ppocr.engine.PPOcrV6Result;
import net.dreamlu.mica.ai.ppocr.utils.CropUtil;
import nu.pattern.OpenCV;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.Rect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 本地 PP-OCRv6 引擎（mica-ppocr-core），纯 ONNX 推理，零 PaddlePaddle 依赖。
 *
 * <p><b>为什么作为默认 OCR 引擎：</b></p>
 * <ul>
 *   <li>精度显著高于 Tess4J，尤其对中文、艺术字、低对比度图片；</li>
 *   <li>识别结果自带四边形坐标（{@code PPOcrV6Result.box()}），无需像百度基础版
 *       那样额外做像素定位；</li>
 *   <li>完全离线，数据不出网，适合隐私敏感场景；</li>
 *   <li>模型已内置在 resources 中（tiny 档约 6MB），开箱即用。</li>
 * </ul>
 *
 * <p>引擎在 {@link #init()} 中懒加载一次（加载 ONNX 模型开销较大），
 * 后续识别调用用 synchronized 串行化，避免并发下原生资源冲突。</p>
 */
@Service
public class PpOcrService {

    private static final Logger log = LoggerFactory.getLogger(PpOcrService.class);

    private final PpOcrProperties properties;
    /** 识别结果整理器：过滤幻觉、还原空格、把碎框合并成语义单元。 */
    private final OcrResultRefiner refiner;
    /** 裁剪增强器：内边距、超长行分段、低置信重试变体（第二批精度优化）。 */
    private final PpOcrEnhancer enhancer;
    private volatile PPOcrV6Engine engine;
    private volatile boolean available = false;

    public PpOcrService(PpOcrProperties properties, OcrResultRefiner refiner) {
        this(properties, refiner, new PpOcrEnhancer(properties));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PpOcrService(PpOcrProperties properties, OcrResultRefiner refiner, PpOcrEnhancer enhancer) {
        this.properties = properties;
        this.refiner = refiner;
        this.enhancer = enhancer;
    }

    /**
     * 启动时初始化引擎与模型。若模型缺失或加载失败，标记不可用，
     * 由 {@link SmartOcrService} 降级到其他 OCR 引擎，不影响应用启动。
     */
    @PostConstruct
    public void init() {
        if (!properties.isEnabled()) {
            log.info("本地 PP-OCR 已在配置中关闭");
            return;
        }
        try {
            // OpenCV 原生库必须先加载，否则 Imgcodecs/Mat 会报 UnsatisfiedLinkError
            OpenCV.loadShared();

            String det = extractToTempFile(properties.getDetModelPath());
            String rec = extractToTempFile(properties.getRecModelPath());
            String dict = extractToTempFile(properties.getRecCharDictPath());

            PPOcrV6Config config = PPOcrV6Config.builder()
                    .detModelPath(det)
                    .recModelPath(rec)
                    .recCharDictPath(dict)
                    .intraOpNumThreads(properties.getIntraOpNumThreads())
                    // 检测召回调参（P0-01）：降低二值化/框阈值、加大扩框比例
                    .detLimitSideLen(properties.getDetLimitSideLen())
                    .detLimitType(properties.getDetLimitType())
                    .detMaxSideLimit(properties.getDetMaxSideLimit())
                    .detThresh(properties.getDetThresh())
                    .detBoxThresh(properties.getDetBoxThresh())
                    .detUnclipRatio(properties.getDetUnclipRatio())
                    .build();
            this.engine = new PPOcrV6Engine(config);
            this.available = true;
            log.info("本地 PP-OCR 引擎初始化成功（{}，线程数 {}）",
                    describeRecModel(properties.getRecModelPath()), properties.getIntraOpNumThreads());
            verifyRecDictAlignment(rec, dict);
        } catch (Throwable e) {
            // 用 Throwable 捕获：原生库加载失败可能是 Error 而非 Exception
            log.warn("本地 PP-OCR 初始化失败，将降级到其他 OCR 引擎：{}", e.getMessage());
            this.available = false;
        }
    }

    /**
     * 从模型路径推断档位，仅用于启动日志（tiny/small/medium 由路径目录区分）。
     *
     * @param recModelPath 配置中的 rec 模型路径
     * @return 可读的档位描述
     */
    private String describeRecModel(String recModelPath) {
        if (recModelPath == null) {
            return "未知档位";
        }
        String p = recModelPath.replace('\\', '/').toLowerCase();
        for (String tier : new String[]{"tiny", "small", "medium"}) {
            if (p.contains("/" + tier + "/")) {
                return tier + " 档";
            }
        }
        return "自定义";
    }

    /**
     * 启动自检：rec 模型输出类别数必须等于「字典行数 + blank（+ 可选空格）」。
     *
     * <p>这是微调换模型时最容易踩的坑：只换 {@code rec.onnx} 不换 {@code dict.txt}（或反之），
     * 推理不会报错，但索引与字符整体错位，识别结果是乱码。这里在启动时就把不匹配喊出来，
     * 避免上线后才发现。</p>
     *
     * <p>两种合法配对：</p>
     * <ul>
     *   <li>{@code dict + 1}：空格已作为普通字符写在字典里（本地原 small 字典 18713 → 输出 18714）；</li>
     *   <li>{@code dict + 2}：字典不含空格，空格由 PaddleOCR 在末尾追加（微调版 18708 → 输出 18710）。</li>
     * </ul>
     *
     * <p>自检失败只记日志，不影响识别可用性（{@link #available} 保持 true）。</p>
     *
     * @param recModelPath 已解密/落地的 rec 模型路径
     * @param dictPath     已落地的字典路径
     */
    private void verifyRecDictAlignment(String recModelPath, String dictPath) {
        try {
            int dictLines = 0;
            for (String line : Files.readAllLines(new File(dictPath).toPath(), StandardCharsets.UTF_8)) {
                if (!line.trim().isEmpty()) {
                    dictLines++;
                }
            }
            long recClasses;
            try (OrtEnvironment env = OrtEnvironment.getEnvironment();
                 OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
                 OrtSession session = env.createSession(recModelPath, opts)) {
                Map<String, NodeInfo> outputs = session.getOutputInfo();
                NodeInfo first = outputs.values().iterator().next();
                long[] shape = ((TensorInfo) first.getInfo()).getShape();
                recClasses = shape[shape.length - 1];
            }
            long plusOne = dictLines + 1L;
            long plusTwo = dictLines + 2L;
            if (recClasses == plusTwo) {
                log.info("rec 模型自检通过：输出类别 {} = 字典 {} 行 + blank + 空格（空格类在解码时丢弃，由结果整理器重建）",
                        recClasses, dictLines);
            } else if (recClasses == plusOne) {
                log.info("rec 模型自检通过：输出类别 {} = 字典 {} 行 + blank", recClasses, dictLines);
            } else {
                log.warn("rec 模型与字典不配对：模型输出类别 {}，字典 {} 行（应为 {} 或 {}）。"
                        + "识别结果会整体错位，请确认 rec.onnx 与 dict.txt 来自同一次导出",
                        recClasses, dictLines, plusOne, plusTwo);
            }
        } catch (Throwable e) {
            log.debug("rec 模型自检跳过（无法读取模型元信息）：{}", e.getMessage());
        }
    }

    /**
     * 本引擎是否可用（配置启用且模型加载成功）。
     *
     * @return true 表示可以执行识别
     */
    public boolean isAvailable() {
        return available && engine != null;
    }

    /**
     * 识别图片文字（自带坐标）。
     *
     * @param image 原图
     * @param lang  语言提示（PP-OCR 模型为中英混合，此参数仅用于日志）
     * @return 文本行列表
     */
    public List<OcrLine> recognize(BufferedImage image, String lang) {
        return recognize(image, lang, null);
    }

    /** P2-2：带照片区跳过计数的识别入口。 */
    public List<OcrLine> recognize(BufferedImage image, String lang, int[] photoSkippedOut) {
        return refiner.refine(toLines(runEngineMultiScale(image)), image, photoSkippedOut);
    }

    /** P2-2：带照片区跳过计数的自动检测入口。 */
    public OcrDetection detectLanguage(BufferedImage image, int[] photoSkippedOut) {
        List<OcrLine> lines = recognize(image, "auto", photoSkippedOut);

        int cjk = 0;
        int latin = 0;
        for (OcrLine line : lines) {
            for (int i = 0; i < line.getText().length(); i++) {
                char ch = line.getText().charAt(i);
                if (ch >= 0x2E80 && ch <= 0x9FFF) cjk++;
                else if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) latin++;
            }
        }
        boolean chineseDominant = cjk >= 4 && latin <= cjk * 6;
        String detected = chineseDominant ? "chi_sim" : "eng";
        log.info("PP-OCR 自动检测源语言：{}（CJK={}, Latin={}）", detected, cjk, latin);
        return new OcrDetection(detected, lines);
    }

    /**
     * 诊断用：返回未经过滤/合并的原始识别行（包内可见，不对业务开放）。
     * 用于对比 OCR 引擎输出与整理后结果的差异，定位漏行是检测问题还是过滤问题。
     */
    List<OcrLine> recognizeUnrefined(BufferedImage image) {
        return toLines(runEngineMultiScale(image));
    }

    /**
     * 自动检测源语言并识别。
     *
     * <p>PP-OCR 的 tiny 模型是中英混合字典，这里根据识别文本里的 CJK 字符占比
     * 判断源语言，并直接复用识别结果，避免二次推理。</p>
     *
     * @param image 原图
     * @return 检测结果
     */
    public OcrDetection detectLanguage(BufferedImage image) {
        List<OcrLine> lines = recognize(image, "auto");

        int cjk = 0;
        int latin = 0;
        for (OcrLine line : lines) {
            for (int i = 0; i < line.getText().length(); i++) {
                char ch = line.getText().charAt(i);
                if (ch >= 0x2E80 && ch <= 0x9FFF) cjk++;
                else if ((ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z')) latin++;
            }
        }
        // 判定按「中文占比」而不是单纯的字符数量对比：证书类图片的底纹、边框、
        // 防伪码里印满英文，字符数会远远超过正文中文，只看谁多必然误判成英文。
        // 只要出现 4 个以上 CJK 字符且英文不超过中文的 6 倍，就认为主体是中文。
        boolean chineseDominant = cjk >= 4 && latin <= cjk * 6;
        String detected = chineseDominant ? "chi_sim" : "eng";
        log.info("PP-OCR 自动检测源语言：{}（CJK={}, Latin={}）", detected, cjk, latin);
        return new OcrDetection(detected, lines);
    }

    /**
     * 调用 ONNX 引擎推理。
     *
     * <p>用 synchronized 串行化：PPOcrV6Engine 内部持有可变的推理状态与原生句柄，
     * 并发调用不安全。</p>
     *
     * @param image 原图
     * @return 识别结果列表
     */
    /**
     * 多尺度识别（P0-01 召回修复的关键手段）。
     *
     * <p>tiny 检测模型对彩色大标题、反白徽标容易漏检，单尺度识别无法补回。
     * 这里按配置的比例（默认 1.0 与 1.5）分别跑一遍完整 OCR，
     * 再把放大尺度下的坐标按比例映射回原图，交给 {@link OcrResultRefiner} 去重合并。
     * 任一尺度失败只记日志跳过，不影响整体识别。</p>
     *
     * @param image 原图
     * @return 多尺度累计的原始识别结果
     */
    private List<PPOcrV6Result> runEngineMultiScale(BufferedImage image) {
        double[] scales = parseScales(properties.getUpscaleScales());
        if (scales.length <= 1) {
            return runEngine(image);
        }
        List<PPOcrV6Result> all = new ArrayList<>();
        long start = System.currentTimeMillis();
        for (double scale : scales) {
            try {
                boolean original = scale <= 1.01;
                BufferedImage input = original ? image : scaleImage(image, scale);
                for (PPOcrV6Result result : recognizeInput(input)) {
                    all.add(original ? result
                            : new PPOcrV6Result(result.text(), result.score(),
                                rescaleBox(result.box(), scale)));
                }
            } catch (Exception e) {
                log.warn("尺度 {} 识别失败，跳过：{}", scale, e.getMessage());
            }
        }
        log.info("多尺度 OCR 完成：{} 个尺度，累计 {} 条，耗时 {}ms",
                scales.length, all.size(), System.currentTimeMillis() - start);
        return all;
    }

    /**
     * 小字增强入口：{@code adaptive}（默认）只重识别检测到的小字区域，
     * {@code grid} 才做整图重叠切块。
     *
     * <p>检测端会把输入缩放到 {@code det-limit-side-len}（默认 960），
     * 2560 宽图里的 14px 小字缩到 5px 就会漏检。adaptive 先跑一遍整图，
     * 按框高挑出小字并聚类，只对这几块放大重识别——推理次数与"小字区域面积"
     * 成正比，而不是与整图块数成正比。</p>
     */
    private List<PPOcrV6Result> recognizeInput(BufferedImage input) {
        if (!properties.isDetTileEnabled()) {
            return runEngine(input);
        }
        if ("grid".equalsIgnoreCase(properties.getDetTileMode())) {
            return recognizeGrid(input);
        }
        return recognizeAdaptive(input);
    }

    /** 整图重叠切块（旧策略，耗时随块数线性增加，保留给极端大图）。 */
    private List<PPOcrV6Result> recognizeGrid(BufferedImage input) {
        List<Rectangle> tiles = tileRects(input.getWidth(), input.getHeight(),
                properties.getDetTileLongSide(), properties.getDetTileOverlap());
        if (tiles.size() <= 1) {
            return runEngine(input);
        }
        long start = System.currentTimeMillis();
        List<PPOcrV6Result> all = new ArrayList<>();
        for (Rectangle rect : tiles) {
            BufferedImage tile = copyRegion(input, rect, 1.0);
            for (PPOcrV6Result result : runEngine(tile)) {
                all.add(shift(result, rect.x, rect.y, 1.0));
            }
        }
        List<PPOcrV6Result> deduped = dedupeTiledOverlap(all);
        log.info("大图分块 OCR 完成：{} 块，累计 {} 条，去重后 {} 条，耗时 {}ms",
                tiles.size(), all.size(), deduped.size(), System.currentTimeMillis() - start);
        return deduped;
    }

    /** 自适应小字增强：整图识别后只放大重识别小字聚类区域。 */
    private List<PPOcrV6Result> recognizeAdaptive(BufferedImage input) {
        List<PPOcrV6Result> base = runEngine(input);
        List<Rectangle> regions = smallTextRegions(base, input.getWidth(), input.getHeight());
        if (regions.isEmpty()) {
            return base;
        }
        double scale = Math.max(1.5, Math.min(3.0, properties.getDetSmallTextScale()));
        long start = System.currentTimeMillis();
        List<PPOcrV6Result> all = new ArrayList<>(base);
        for (Rectangle region : regions) {
            BufferedImage crop = copyRegion(input, region, scale);
            for (PPOcrV6Result result : runEngine(crop)) {
                all.add(shift(result, region.x, region.y, scale));
            }
        }
        List<PPOcrV6Result> deduped = dedupeTiledOverlap(all);
        log.info("小字自适应重识别：整图 {} 条，小字区域 {} 个（{}x），合计 {} 条，耗时 {}ms",
                base.size(), regions.size(), scale, deduped.size(),
                System.currentTimeMillis() - start);
        return deduped;
    }

    /** 把小字框按空间邻近聚类成最多 N 个待重识别区域。 */
    List<Rectangle> smallTextRegions(List<PPOcrV6Result> results, int width, int height) {
        int maxHeight = Math.max(8, properties.getDetSmallTextHeight());
        List<Rectangle> seeds = new ArrayList<>();
        List<Integer> heights = new ArrayList<>();
        for (PPOcrV6Result result : results) {
            Rectangle box = boundingRect(result.box());
            if (box.height <= maxHeight && box.width >= Math.max(8, box.height)
                    && box.height >= 4) {
                seeds.add(box);
                heights.add(box.height);
            }
        }
        if (seeds.isEmpty()) {
            return List.of();
        }
        int margin = Math.max(10, (int) Math.round(median(heights) * 3));
        List<Rectangle> clusters = new ArrayList<>();
        for (Rectangle seed : seeds) {
            Rectangle grown = expand(seed, margin, width, height);
            int hit = -1;
            for (int i = 0; i < clusters.size(); i++) {
                if (clusters.get(i).intersects(grown)) {
                    hit = i;
                    break;
                }
            }
            if (hit >= 0) {
                clusters.set(hit, clusters.get(hit).union(grown));
            } else {
                clusters.add(grown);
            }
        }
        // 合并后可能又产生相交，做一轮收敛
        for (int i = 0; i < clusters.size(); i++) {
            for (int j = clusters.size() - 1; j > i; j--) {
                if (clusters.get(i).intersects(clusters.get(j))) {
                    clusters.set(i, clusters.get(i).union(clusters.get(j)));
                    clusters.remove(j);
                }
            }
        }
        List<Rectangle> regions = new ArrayList<>();
        for (Rectangle cluster : clusters) {
            Rectangle region = expand(cluster, margin / 2, width, height);
            if (region.width < 16 || region.height < 10) {
                continue;
            }
            // 区域过大说明整图都是小字，局部放大的收益抵不过耗时
            if ((long) region.width * region.height > (long) width * height * 2 / 5) {
                continue;
            }
            regions.add(region);
        }
        regions.sort(Comparator.comparingLong(
                (Rectangle r) -> (long) r.width * r.height).reversed());
        int limit = Math.max(1, properties.getDetSmallTextMaxRegions());
        return regions.size() <= limit ? regions : new ArrayList<>(regions.subList(0, limit));
    }

    private Rectangle expand(Rectangle box, int margin, int width, int height) {
        int x = Math.max(0, box.x - margin);
        int y = Math.max(0, box.y - margin);
        int right = Math.min(width, box.x + box.width + margin);
        int bottom = Math.min(height, box.y + box.height + margin);
        return new Rectangle(x, y, Math.max(1, right - x), Math.max(1, bottom - y));
    }

    private static int median(List<Integer> values) {
        List<Integer> sorted = new ArrayList<>(values);
        sorted.sort(Integer::compareTo);
        return sorted.get(sorted.size() / 2);
    }

    /** 复制区域并按比例放大（画到独立的 INT_RGB 上，避免共享父图 buffer）。 */
    private BufferedImage copyRegion(BufferedImage source, Rectangle rect, double scale) {
        int w = Math.max(1, (int) Math.round(rect.width * scale));
        int h = Math.max(1, (int) Math.round(rect.height * scale));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                    java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(source.getSubimage(rect.x, rect.y, rect.width, rect.height),
                    0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /** 把局部坐标映射回整图：先除以放大倍数，再加区域偏移。 */
    private PPOcrV6Result shift(PPOcrV6Result result, int offsetX, int offsetY, double scale) {
        int[][] shifted = new int[result.box().length][2];
        for (int i = 0; i < shifted.length; i++) {
            shifted[i][0] = (int) Math.round(result.box()[i][0] / scale) + offsetX;
            shifted[i][1] = (int) Math.round(result.box()[i][1] / scale) + offsetY;
        }
        return new PPOcrV6Result(result.text(), result.score(), shifted);
    }

    /** 重叠区同一行会被相邻两块各识别一次：文本相同且框 IoU ≥ 0.5 时只保留一个。 */
    List<PPOcrV6Result> dedupeTiledOverlap(List<PPOcrV6Result> results) {
        List<PPOcrV6Result> sorted = new ArrayList<>(results);
        sorted.sort(Comparator
                .comparingInt((PPOcrV6Result r) -> boundingRect(r.box()).y)
                .thenComparingInt(r -> boundingRect(r.box()).x));
        List<PPOcrV6Result> kept = new ArrayList<>(sorted.size());
        for (PPOcrV6Result candidate : sorted) {
            boolean duplicate = false;
            for (PPOcrV6Result existing : kept) {
                if (sameText(candidate.text(), existing.text())
                        && iou(boundingRect(candidate.box()), boundingRect(existing.box())) >= 0.5) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                kept.add(candidate);
            }
        }
        return kept;
    }

    /** 忽略空白差异的文本相等判断（不同尺度/裁剪的空格可能不同）。 */
    private boolean sameText(String a, String b) {
        return a != null && b != null && a.replaceAll("\\s+", "").equals(b.replaceAll("\\s+", ""));
    }

    /** 两个外接矩形的交并比。 */
    private double iou(Rectangle a, Rectangle b) {
        Rectangle inter = a.intersection(b);
        if (inter.isEmpty()) {
            return 0;
        }
        double intersection = (double) inter.width * inter.height;
        double union = (double) a.width * a.height + (double) b.width * b.height - intersection;
        return union <= 0 ? 0 : intersection / union;
    }

    /** 计算重叠分块矩形（纯函数，便于单测）；tileSize 为块边长，overlap 为相邻块重叠比例。 */
    static List<Rectangle> tileRects(int width, int height, int tileSize, double overlap) {
        int tile = Math.max(256, tileSize);
        double safeOverlap = Math.max(0, Math.min(0.4, overlap));
        int step = Math.max(1, (int) Math.round(tile * (1 - safeOverlap)));
        int cols = width <= tile ? 1 : (int) Math.ceil((width - tile) / (double) step) + 1;
        int rows = height <= tile ? 1 : (int) Math.ceil((height - tile) / (double) step) + 1;
        int lastX = Math.max(0, width - tile);
        int lastY = Math.max(0, height - tile);
        List<Rectangle> out = new ArrayList<>(cols * rows);
        for (int r = 0; r < rows; r++) {
            int y = r == rows - 1 ? lastY : Math.min(r * step, lastY);
            for (int c = 0; c < cols; c++) {
                int x = c == cols - 1 ? lastX : Math.min(c * step, lastX);
                out.add(new Rectangle(x, y, Math.min(tile, width - x), Math.min(tile, height - y)));
            }
        }
        return out;
    }

    /** 解析 {@code 1.0,1.5} 形式的多尺度配置，非法值忽略，最多保留 3 个尺度。 */
    private double[] parseScales(String value) {
        if (value == null || value.isBlank()) {
            return new double[]{1.0};
        }
        List<Double> scales = new ArrayList<>();
        for (String part : value.split(",")) {
            try {
                double scale = Double.parseDouble(part.trim());
                if (scale >= 0.3 && scale <= 2.5) {
                    scales.add(scale);
                }
            } catch (NumberFormatException ignored) {
                // 非法配置跳过，使用默认尺度
            }
        }
        if (scales.isEmpty()) {
            scales.add(1.0);
        }
        return scales.stream().limit(3).mapToDouble(Double::doubleValue).toArray();
    }

    /** 按比例放大图片（双三次插值），用于第二尺度的检测输入。 */
    private BufferedImage scaleImage(BufferedImage source, double scale) {
        int w = (int) Math.round(source.getWidth() * scale);
        int h = (int) Math.round(source.getHeight() * scale);
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                    java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(source, 0, 0, w, h, null);
        } finally {
            g.dispose();
        }
        return out;
    }

    /** 把放大尺度下的四边形坐标映射回原图。 */
    private int[][] rescaleBox(int[][] box, double scale) {
        int[][] out = new int[box.length][2];
        for (int i = 0; i < box.length; i++) {
            out[i][0] = (int) Math.round(box[i][0] / scale);
            out[i][1] = (int) Math.round(box[i][1] / scale);
        }
        return out;
    }

    /**
     * 调用 ONNX 引擎推理。
     *
     * <p><b>流程（第二批精度优化）：</b></p>
     * <ol>
     *   <li>检测 → 过高框按水平投影切行；</li>
     *   <li>逐框裁剪 → {@link PpOcrEnhancer#prepare} 生成识别输入
     *       （复制边框内边距 / 超长行按墨迹低谷分段）；</li>
     *   <li>所有裁剪一次性批量识别，分段结果按阅读顺序拼回整行；</li>
     *   <li>置信度低于 {@code rec-retry-score} 的行，用放大/均衡/二值化变体重试，
     *       分数增益超过阈值才采纳，命中条数与耗时写日志。</li>
     * </ol>
     *
     * <p>用 synchronized 串行化：PPOcrV6Engine 内部持有可变的推理状态与原生句柄，
     * 并发调用不安全。</p>
     *
     * @param image 原图
     * @return 识别结果列表
     */
    private synchronized List<PPOcrV6Result> runEngine(BufferedImage image) {
        if (!isAvailable()) {
            throw new IllegalStateException("本地 PP-OCR 引擎不可用");
        }
        Mat mat = toMat(image);
        List<Mat> crops = new ArrayList<>();
        List<Mat> inputs = new ArrayList<>();
        try {
            PPOcrV6Engine.DetectResult detection = engine.detect(mat);
            int[][][] boxes = splitOversizedBoxes(image, detection.boxes());
            if (boxes.length == 0) {
                return List.of();
            }
            List<RecPlan> plans = new ArrayList<>();
            for (int[][] box : boxes) {
                Mat crop = CropUtil.cropByPolys(mat, new int[][][]{box}).get(0);
                if (crop == null || crop.empty()) {
                    continue;
                }
                crops.add(crop);
                List<Mat> parts;
                try {
                    parts = enhancer.prepare(crop);
                } catch (Throwable e) {
                    log.warn("裁剪增强失败，退回原始裁剪：{}", e.getMessage());
                    parts = List.of(crop.clone());
                }
                if (parts.isEmpty()) {
                    continue;
                }
                RecPlan plan = new RecPlan(box, crop, inputs.size(), parts.size());
                plans.add(plan);
                inputs.addAll(parts);
            }
            if (inputs.isEmpty()) {
                return List.of();
            }

            PPOcrV6Engine.RecognizeResult recognized = engine.recognize(inputs);
            for (RecPlan plan : plans) {
                combineParts(plan, recognized);
            }
            retryLowConfidence(plans);
            // 第四批：行首被检测框切掉的字（「一键起飞」只框到「键起飞」）向左补齐
            completeLeadingGlyphs(image, mat, plans);

            List<PPOcrV6Result> results = new ArrayList<>(plans.size());
            for (RecPlan plan : plans) {
                if (plan.text == null || plan.text.isBlank()) {
                    continue;
                }
                results.add(new PPOcrV6Result(plan.text, plan.score, plan.box));
            }
            return results;
        } finally {
            // 先释放识别输入（可能是裁剪的子视图或增强产物），再释放原始裁剪与整图
            for (Mat input : inputs) {
                input.release();
            }
            for (Mat crop : crops) {
                crop.release();
            }
            mat.release();
        }
    }

    /** 单次检测框的识别计划：首轮占用的输入区间 + 分段拼接后的文本与分数。 */
    private static final class RecPlan {
        private int[][] box;
        private final Mat crop;
        private final int offset;
        private final int partCount;
        private String text = "";
        private float score = 0f;

        private RecPlan(int[][] box, Mat crop, int offset, int partCount) {
            this.box = box;
            this.crop = crop;
            this.offset = offset;
            this.partCount = partCount;
        }

        /** 是否为超长行分段（分段已解决压缩问题，不再参与低置信重试）。 */
        private boolean chunked() {
            return partCount > 1;
        }
    }

    /** 把首轮批量识别的分段结果拼回整行，分数取各段平均。 */
    private void combineParts(RecPlan plan, PPOcrV6Engine.RecognizeResult recognized) {
        int end = Math.min(plan.offset + plan.partCount, recognized.texts().length);
        List<String> texts = new ArrayList<>(plan.partCount);
        float sum = 0f;
        int count = 0;
        for (int k = plan.offset; k < end; k++) {
            texts.add(recognized.texts()[k]);
            sum += recognized.scores()[k];
            count++;
        }
        plan.text = PpOcrEnhancer.joinChunkTexts(texts);
        plan.score = count == 0 ? 0f : sum / count;
    }

    /**
     * 低置信重试：分数最低的若干行用增强变体再识别一次，明显更好才采纳。
     *
     * <p>候选按分数升序取前 {@code rec-retry-max} 条，每条最多 3 张变体，
     * 第二批统一推理，控制最坏情况下的额外耗时。</p>
     */
    private void retryLowConfidence(List<RecPlan> plans) {
        float threshold = properties.getRecRetryScore();
        int budget = properties.getRecRetryMax();
        float minGain = properties.getRecRetryMinGain();
        if (!properties.isRecEnhanceEnabled() || threshold <= 0 || budget <= 0 || plans.isEmpty()) {
            return;
        }
        /*
         * P0-4：大标题（框高 ≥32px）即使分数高于普通低置信阈值，也可能因装饰字体
         * 读成形近字（「洗涤建议 → 8X 风」）。这里把门槛放宽到 0.92，
         * 并单独记录命中数；采纳仍要求分数至少提升 minGain。
         */
        List<RecPlan> candidates = plans.stream()
                .filter(plan -> !plan.chunked() && isRetryCandidate(plan, threshold)
                        && plan.crop.rows() >= 8 && plan.text != null && !plan.text.isBlank())
                .sorted(java.util.Comparator.comparingDouble(plan -> plan.score))
                .limit(budget)
                .toList();
        if (candidates.isEmpty()) {
            return;
        }

        List<Mat> variants = new ArrayList<>();
        List<RecPlan> owners = new ArrayList<>();
        try {
            for (RecPlan plan : candidates) {
                try {
                    for (Mat variant : enhancer.retryVariants(plan.crop)) {
                        variants.add(variant);
                        owners.add(plan);
                    }
                } catch (Throwable e) {
                    log.warn("重试变体生成失败：{}", e.getMessage());
                }
            }
            if (variants.isEmpty()) {
                return;
            }
            PPOcrV6Engine.RecognizeResult recognized = engine.recognize(variants);
            int improved = 0;
            int titleImproved = 0;
            for (int i = 0; i < variants.size(); i++) {
                RecPlan plan = owners.get(i);
                String text = recognized.texts()[i];
                float score = recognized.scores()[i];
                if (text == null || text.isBlank() || score <= plan.score + minGain) {
                    continue;
                }
                boolean largeTitle = isLargeTitle(plan);
                if (!largeTitle && properties.isRecRetryPreserveStructure()
                        && !PpOcrEnhancer.preservesStructure(plan.text, text)) {
                    log.debug("低置信重试丢弃（丢失数字/CJK 结构）：{} → {}", plan.text, text);
                    continue;
                }
                /*
                 * 大标题允许结构变化（「8X 风」是数字+字母+汉字，正确标题是纯汉字）；
                 * 但要求新结果置信度更高，且至少包含 2 个 CJK/字母数字字符，
                 * 防止把乱码换成同样不可信的短串。
                 */
                if (largeTitle && !meaningfulText(text)) {
                    continue;
                }
                log.debug("{}重试命中：{}（{}）→ {}（{}）",
                        largeTitle ? "大标题二次识别" : "低置信", plan.text, plan.score, text, score);
                plan.text = text;
                plan.score = score;
                improved++;
                if (largeTitle) titleImproved++;
            }
            log.info("低置信重试：候选 {} 行，变体 {} 张，命中 {} 行（大标题 {}）",
                    candidates.size(), variants.size(), improved, titleImproved);
        } finally {
            for (Mat variant : variants) {
                variant.release();
            }
        }
    }

    /** 低置信候选：普通低置信阈值，或大标题放宽到 0.92。 */
    private boolean isRetryCandidate(RecPlan plan, float threshold) {
        return plan.score < threshold || (isLargeTitle(plan) && plan.score < 0.92f);
    }

    /** 是否为需要二次识别的大字标题。 */
    private boolean isLargeTitle(RecPlan plan) {
        return boundingRect(plan.box).height >= 32;
    }

    /** 二次识别结果是否至少有 2 个有效字符（CJK 或拉丁字母/数字）。 */
    private boolean meaningfulText(String text) {
        if (text == null) return false;
        int count = 0;
        for (char ch : text.toCharArray()) {
            if ((ch >= 0x4E00 && ch <= 0x9FFF)
                    || (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')) {
                count++;
            }
        }
        return count >= 2;
    }

    /**
     * 行首裁字补齐（第四批）。
     *
     * <p>DB 检测框对「一」这种单横笔、左侧带圆角边框的标签容易从第二个字开始框，
     * 于是「一键起飞」变成「键起飞」。这里只对短中文行做检查：若框左侧一条窄带里
     * 存在与字同色的墨迹（说明紧邻处还有笔画），就向左扩一截重新识别；只有当新结果
     * 恰好是「多一个汉字 + 原文」、且置信度不明显下降时才采纳。默认每图最多补 12 行。</p>
     *
     * <p>这样既不动检测阈值（不引入新的误检），也不会把所有行都重识别一遍。</p>
     */
    private void completeLeadingGlyphs(BufferedImage image, Mat mat, List<RecPlan> plans) {
        if (!properties.isLeadingGlyphRepairEnabled() || plans.isEmpty()) {
            return;
        }
        int limit = Math.max(0, properties.getLeadingGlyphRepairMax());
        if (limit == 0) {
            return;
        }
        List<RecPlan> candidates = new ArrayList<>();
        List<Rectangle> expandedBoxes = new ArrayList<>();
        for (RecPlan plan : plans) {
            String text = plan.text == null ? "" : plan.text.trim();
            if (text.length() < 2 || text.length() > 6 || !OcrDomainCorrector.isCjkOnly(text)) {
                continue;
            }
            Rectangle box = boundingRect(plan.box);
            if (box.height < 14 || box.width < 16 || box.x <= 3) {
                continue;
            }
            int pad = Math.max(6, (int) Math.round(box.height * 0.7));
            Rectangle band = new Rectangle(Math.max(0, box.x - pad), box.y,
                    Math.min(pad, box.x), box.height);
            if (band.width < 6 || otherPlanCovers(plans, plan, band)) {
                continue;
            }
            if (!hasInkInBand(image, band)) {
                continue;
            }
            candidates.add(plan);
            expandedBoxes.add(new Rectangle(Math.max(0, box.x - pad), Math.max(0, box.y - 2),
                    Math.min(image.getWidth() - Math.max(0, box.x - pad), box.width + pad + 2),
                    Math.min(image.getHeight() - Math.max(0, box.y - 2), box.height + 4)));
            if (candidates.size() >= limit) {
                break;
            }
        }
        if (candidates.isEmpty()) {
            return;
        }

        List<Mat> inputs = new ArrayList<>();
        try {
            for (Rectangle rect : expandedBoxes) {
                Mat crop = new Mat(mat, new Rect(rect.x, rect.y,
                        Math.min(rect.width, mat.cols() - rect.x),
                        Math.min(rect.height, mat.rows() - rect.y))).clone();
                List<Mat> parts = enhancer.prepare(crop);
                crop.release();
                if (parts.isEmpty()) {
                    continue;
                }
                inputs.add(parts.get(0));
                for (int k = 1; k < parts.size(); k++) {
                    parts.get(k).release();
                }
            }
            if (inputs.size() != candidates.size()) {
                return;
            }
            PPOcrV6Engine.RecognizeResult recognized = engine.recognize(inputs);
            int repaired = 0;
            for (int i = 0; i < candidates.size(); i++) {
                RecPlan plan = candidates.get(i);
                String candidate = recognized.texts()[i];
                float score = recognized.scores()[i];
                if (!acceptsLeadingCompletion(plan.text, candidate, plan.score, score)) {
                    continue;
                }
                log.debug("行首补齐：{}（{}）→ {}（{}）", plan.text, plan.score, candidate, score);
                plan.text = candidate.trim();
                plan.score = score;
                plan.box = toQuad(expandedBoxes.get(i));
                repaired++;
            }
            if (repaired > 0) {
                log.info("行首裁字补齐：候选 {} 行，命中 {} 行", candidates.size(), repaired);
            } else {
                log.debug("行首裁字补齐：候选 {} 行，均未通过验收", candidates.size());
            }
        } catch (Throwable e) {
            log.warn("行首补齐失败，保持原结果：{}", e.getMessage());
        } finally {
            for (Mat input : inputs) {
                input.release();
            }
        }
    }

    /**
     * 候选是否只是「原文前多一个汉字」。额外要求置信度不低于 0.85 且相对首轮下降不超过 0.08，
     * 防止为了补字把整行换成另一个猜测。
     */
    static boolean acceptsLeadingCompletion(String original, String candidate,
                                            float originalScore, float candidateScore) {
        if (original == null || candidate == null) {
            return false;
        }
        String base = original.trim();
        String text = candidate.trim();
        if (base.isEmpty() || text.length() != base.length() + 1 || !text.endsWith(base)) {
            return false;
        }
        char extra = text.charAt(0);
        if (extra < 0x4E00 || extra > 0x9FFF) {
            return false;
        }
        return candidateScore >= 0.85f && candidateScore >= originalScore - 0.08f;
    }

    /** 左侧窄带里是否有「和底色明显不同」的像素；纯渐变/纯色背景不触发。 */
    private boolean hasInkInBand(BufferedImage image, Rectangle band) {
        if (image == null || band.width < 3 || band.height < 3) {
            return false;
        }
        List<Integer> values = new ArrayList<>(band.width * Math.min(band.height, 64));
        int step = Math.max(1, band.height / 48);
        for (int y = band.y; y < band.y + band.height; y += step) {
            for (int x = band.x; x < band.x + band.width; x++) {
                values.add(gray(image.getRGB(x, y)));
            }
        }
        if (values.isEmpty()) {
            return false;
        }
        values.sort(Integer::compareTo);
        int median = values.get(values.size() / 2);
        int count = 0;
        for (int value : values) {
            if (Math.abs(value - median) >= 40) {
                count++;
            }
        }
        return count >= Math.max(10, (int) Math.round(values.size() * 0.04));
    }

    /** 左侧带是否已被另一个检测框占用（同一视觉行的相邻词），是则不补，避免把邻词并进来。 */
    private boolean otherPlanCovers(List<RecPlan> plans, RecPlan self, Rectangle band) {
        for (RecPlan other : plans) {
            if (other == self) {
                continue;
            }
            Rectangle box = boundingRect(other.box);
            Rectangle inter = box.intersection(band);
            if (inter.isEmpty()) {
                continue;
            }
            double vertical = (double) inter.height / Math.min(box.height, band.height);
            double horizontal = (double) inter.width / Math.min(box.width, band.width);
            if (vertical >= 0.5 && horizontal >= 0.3) {
                return true;
            }
        }
        return false;
    }

    /**
     * 对明显过高的检测框按水平投影切分成多行。
     *
     * <p>判据：框高超过图片高度的 12% 且大于 60 像素。切分基于「与框内中位底色的
     * 灰度差」统计每行墨迹像素数，连续墨迹行构成一个文本行带，带间空行超过 2 像素
     * 即断开。常规行高的小框原样返回，不做处理。</p>
     */
    private int[][][] splitOversizedBoxes(BufferedImage image, int[][][] boxes) {
        if (boxes == null || boxes.length == 0) {
            return boxes;
        }
        int imageH = image.getHeight();
        List<int[][]> out = new ArrayList<>();
        for (int[][] box : boxes) {
            Rectangle rect = boundingRect(box)
                    .intersection(new Rectangle(0, 0, image.getWidth(), image.getHeight()));
            if (rect.width < 3 || rect.height < 3) {
                continue;
            }
            boolean oversized = rect.height >= 60 && rect.height >= imageH * 0.12;
            if (!oversized) {
                out.add(box);
                continue;
            }
            List<Rectangle> slices = horizontalSlices(image, rect);
            if (slices.size() <= 1) {
                out.add(box);
                continue;
            }
            for (Rectangle slice : slices) {
                out.add(toQuad(slice));
            }
        }
        // 按阅读顺序排序，保证识别结果与坐标一一对应
        out.sort((a, b) -> {
            int ay = boundingRect(a).y;
            int by = boundingRect(b).y;
            return ay != by ? Integer.compare(ay, by) : Integer.compare(boundingRect(a).x, boundingRect(b).x);
        });
        return out.toArray(new int[0][][]);
    }

    /**
     * 在矩形区域内做水平投影，返回切分后的文本行矩形；无有效切分时返回单元素列表。
     *
     * <p>投影信号用「相邻像素灰度差」而不是「与底色的差」：暗色背景加发光特效的
     * 商品图上，光晕会让大半行都偏离底色，按底色统计会把两行连成一条；文字边缘的
     * 灰度跳变则只出现在真正的笔画上，行间空白区的跳变很少。</p>
     */
    private List<Rectangle> horizontalSlices(BufferedImage image, Rectangle area) {
        /*
         * P2-1：逐像素两次 getRGB 改为整行批量读取（复用一个 int[area.width]
         * 行缓冲），几百万次 JNI 调用降到几千次，缩短大图驻留时间。
         */
        int[] row = new int[area.width];
        int[] edges = new int[area.height];
        for (int y = 0; y < area.height; y++) {
            image.getRGB(area.x, area.y + y, area.width, 1, row, 0, area.width);
            int count = 0;
            for (int x = 1; x < area.width; x++) {
                int diff = Math.abs(gray(row[x]) - gray(row[x - 1]));
                if (diff >= 35) {
                    count++;
                }
            }
            edges[y] = count;
        }
        int rowThreshold = Math.max(2, area.width / 60);
        List<int[]> bands = new ArrayList<>();
        int start = -1;
        int last = -1;
        for (int y = 0; y < area.height; y++) {
            if (edges[y] >= rowThreshold) {
                if (start < 0) {
                    start = y;
                }
                last = y;
            } else if (start >= 0 && y - last > 2) {
                if (last - start + 1 >= 8) {
                    bands.add(new int[]{start, last});
                }
                start = -1;
            }
        }
        if (start >= 0 && last - start + 1 >= 8) {
            bands.add(new int[]{start, last});
        }
        if (bands.size() <= 1) {
            return List.of(area);
        }

        List<Rectangle> slices = new ArrayList<>();
        for (int[] band : bands) {
            int top = area.y + band[0];
            int height = band[1] - band[0] + 1;
            int left = area.width;
            int right = 0;
            for (int y = band[0]; y <= band[1]; y++) {
                image.getRGB(area.x, area.y + y, area.width, 1, row, 0, area.width);
                for (int x = 1; x < area.width; x++) {
                    int diff = Math.abs(gray(row[x]) - gray(row[x - 1]));
                    if (diff >= 35) {
                        left = Math.min(left, x);
                        right = Math.max(right, x);
                    }
                }
            }
            if (right <= left) {
                continue;
            }
            slices.add(new Rectangle(area.x + left, top, right - left + 1, height));
        }
        return slices.isEmpty() ? List.of(area) : slices;
    }

    private Rectangle boundingRect(int[][] box) {
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int[] point : box) {
            if (point == null || point.length < 2) {
                continue;
            }
            minX = Math.min(minX, point[0]);
            minY = Math.min(minY, point[1]);
            maxX = Math.max(maxX, point[0]);
            maxY = Math.max(maxY, point[1]);
        }
        if (minX == Integer.MAX_VALUE) {
            return new Rectangle();
        }
        return new Rectangle(minX, minY, Math.max(1, maxX - minX), Math.max(1, maxY - minY));
    }

    private int[][] toQuad(Rectangle rect) {
        return new int[][]{
                {rect.x, rect.y},
                {rect.x + rect.width, rect.y},
                {rect.x + rect.width, rect.y + rect.height},
                {rect.x, rect.y + rect.height}
        };
    }

    /** 采样区域内的灰度中位数作为底色估计。 */
    private int medianGray(BufferedImage image, Rectangle area) {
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

    private int gray(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }

    /**
     * 把 BufferedImage 转成 OpenCV Mat（BGR 格式），零编码往返（内存优化 P1-1）。
     *
     * <p>旧实现「PNG 编码 → toByteArray 再拷一份 → OpenCV 解码」，同一张图在堆里
     * 出现 2~3 份全图副本（照片类内容 PNG 压不动，60~150MB 起步），且编码/解码
     * 是大图 OCR 前置耗时的主要来源。</p>
     *
     * <p>现在直接按像素写入 {@link Mat}：</p>
     * <ul>
     *   <li>{@code TYPE_3BYTE_BGR}：底层字节数组就是 BGR 交错布局，一次性
     *       {@code put} 进 Mat，零拷贝；</li>
     *   <li>其它类型：复用一个 {@code w*3} 行缓冲（KB 级），逐行取 RGB 行、
     *       转成 BGR 后 {@code Mat.put}，堆上只有这一份行缓冲。</li>
     * </ul>
     *
     * @param image 原图
     * @return OpenCV Mat，调用方负责 release
     */
    private Mat toMat(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        Mat mat = new Mat(h, w, CvType.CV_8UC3);
        try {
            if (image.getType() == BufferedImage.TYPE_3BYTE_BGR) {
                byte[] data = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
                mat.put(0, 0, data);
                return mat;
            }
            byte[] bgrRow = new byte[w * 3];
            int[] rgbRow = new int[w];
            for (int y = 0; y < h; y++) {
                image.getRGB(0, y, w, 1, rgbRow, 0, w);
                for (int x = 0; x < w; x++) {
                    int rgb = rgbRow[x];
                    bgrRow[x * 3] = (byte) (rgb & 0xFF);          // B
                    bgrRow[x * 3 + 1] = (byte) ((rgb >> 8) & 0xFF);   // G
                    bgrRow[x * 3 + 2] = (byte) ((rgb >> 16) & 0xFF);  // R
                }
                mat.put(y, 0, bgrRow);
            }
            return mat;
        } catch (Exception e) {
            mat.release();
            throw new IllegalStateException("图片转换 Mat 失败：" + e.getMessage(), e);
        }
    }

    /**
     * 把引擎结果转换为本项目的文本行模型。
     *
     * <p>四边形 box 的 4 个顶点取最小/最大 x、y 得到外接矩形，
     * 正好用于渲染阶段擦除原文和绘制译文。</p>
     *
     * @param results 引擎识别结果
     * @return 文本行列表
     */
    private List<OcrLine> toLines(List<PPOcrV6Result> results) {
        List<OcrLine> lines = new ArrayList<>();
        for (PPOcrV6Result result : results) {
            String text = result.text();
            if (text == null || text.isBlank()) {
                continue;
            }
            Rectangle box = toRectangle(result.box());
            if (box == null) {
                continue;
            }
            lines.add(new OcrLine(text, box, List.of(box), result.score()));
        }
        log.info("PP-OCR 识别完成：{} 行", lines.size());
        return lines;
    }

    /**
     * 把四边形顶点数组转成外接矩形。
     *
     * @param box 形如 [[x1,y1],[x2,y2],[x3,y3],[x4,y4]] 的顶点数组
     * @return 外接矩形；顶点为空时返回 null
     */
    private Rectangle toRectangle(int[][] box) {
        if (box == null || box.length == 0) {
            return null;
        }
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        for (int[] point : box) {
            if (point == null || point.length < 2) continue;
            minX = Math.min(minX, point[0]);
            minY = Math.min(minY, point[1]);
            maxX = Math.max(maxX, point[0]);
            maxY = Math.max(maxY, point[1]);
        }
        if (minX == Integer.MAX_VALUE) {
            return null;
        }
        // 上下各留 1 像素余量，避免擦除时贴到字边缘
        return new Rectangle(Math.max(0, minX - 1), Math.max(0, minY - 1),
                Math.max(1, maxX - minX + 3), Math.max(1, maxY - minY + 3));
    }

    /**
     * 把 classpath 资源提取到系统临时文件。
     *
     * <p>ONNX Runtime 需要文件系统路径而非 classpath 协议，因此必须落盘。
     * 用 deleteOnExit 在 JVM 退出时自动清理。</p>
     *
     * @param path classpath 路径，如 models/ppocr-v6/tiny/det.onnx
     * @return 临时文件的绝对路径
     */
    private String extractToTempFile(String path) throws Exception {
        ClassPathResource resource = new ClassPathResource(path);
        if (!resource.exists()) {
            // 小/中档模型体积大，放在工程根目录 models/ 下而不打进 jar；
            // 配置写成相对路径时，按工作目录解析为本地文件直接就可用
            File direct = new File(path);
            if (direct.isFile()) {
                return direct.getAbsolutePath();
            }
            throw new IllegalStateException("找不到模型资源：" + path);
        }
        String name = new File(path).getName();
        File temp = File.createTempFile("ppocr-" + name + "-", ".tmp");
        temp.deleteOnExit();
        try (InputStream in = resource.getInputStream()) {
            Files.copy(in, temp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        return temp.getAbsolutePath();
    }
}
