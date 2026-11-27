package com.example.demo.service;

import com.example.demo.config.AppProperties;
import com.example.demo.exception.ApiException;
import com.example.demo.model.OcrDetection;
import com.example.demo.model.OcrLine;
import jakarta.annotation.PostConstruct;
import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.Word;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基于 Tess4J 的离线 OCR 服务实现。
 *
 * <p><b>工作流程：</b></p>
 * <ol>
 *   <li>应用启动时（{@link #prepareTessdata()}）把 jar 内置的英文模型解压到本地目录，
 *       做到开箱即用，用户无需单独安装 Tesseract；</li>
 *   <li>收到图片后调用 Tesseract 的原生接口，拿到词级别的识别结果
 *       （每个词 = 文本 + 边界框）；</li>
 *   <li>把纵坐标相近的词聚合成「行」，拼接成完整句子，输出 {@link OcrLine} 列表。</li>
 * </ol>
 *
 * <p><b>关于中文：</b>由于网络受限无法内置体积较大的中文模型，
 * 用户只需把 {@code chi_sim.traineddata} 放入
 * {@code <tessdataPath>/tessdata/} 目录，重启后 {@link #availableLanguages()}
 * 会自动识别到它，前端下拉框随之出现中文选项。</p>
 */
@Service
public class Tess4jOcrService implements OcrService {

    private static final Logger log = LoggerFactory.getLogger(Tess4jOcrService.class);

    /**
     * 白名单：只允许这几个语言组合进入 Tesseract。
     *
     * <p>虽然 Tesseract 理论上支持上百种语言，但本站 UI 只提供这些选项，
     * 做白名单校验可以避免用户传入任意字符串导致原生层抛出难以定位的错误。</p>
     */
    private static final Set<String> SUPPORTED = Set.of("eng", "chi_sim", "eng+chi_sim", "chi_sim+eng");

    /** 内置模型的文件名，同时作为「英文模型是否已就绪」的判断依据。 */
    private static final String TRAINED_DATA = "eng.traineddata";

    /** OCR 配置（模型路径、页面分割模式）。 */
    private final AppProperties properties;

    /** tessdata 目录的父路径，在 {@link #prepareTessdata()} 中初始化。 */
    private Path tessdataParent;

    /**
     * 进程级单例 Tesseract（内存优化 P2-4）。
     *
     * <p>旧实现每次调用 {@code new Tesseract()}：auto 模式下按语言逐个试跑，
     * 一次请求可能创建 2~4 个原生 OCR 实例，而 Tesseract 的原生内存释放依赖
     * 显式 {@code dispose()}，长期跑原生内存只涨不落。改为进程级单例 +
     * synchronized 串行化：原生句柄只创建一次，内存占用恒定。
     * 调用前按需 setDatapath/setLanguage，线程安全由锁保证。</p>
     */
    private final Tesseract tesseract = new Tesseract();

    /**
     * 构造器注入配置对象。
     *
     * @param properties OCR 配置 Bean
     */
    public Tess4jOcrService(AppProperties properties) {
        this.properties = properties;
    }

    /**
     * 应用启动钩子：准备 OCR 模型文件。
     *
     * <p>Tess4J 的 jar 内部自带 {@code tessdata/eng.traineddata} 和 Windows 原生 DLL，
     * 但 Tesseract 的 C++ 原生代码只能读取磁盘上的真实文件，无法直接从 jar 里读。
     * 因此这里在启动时把它解压到配置目录中。</p>
     *
     * <p>用 {@code @PostConstruct} 保证该方法在 Bean 创建后、对外提供服务前执行。
     * 通过判断文件是否存在且非空来避免重复解压（幂等）。</p>
     *
     * @throws ApiException 当 classpath 中找不到内置模型或磁盘写入失败时抛出，
     *                      让应用快速失败而不是带着坏状态启动
     */
    @PostConstruct
    public void prepareTessdata() {
        try {
            // 转成绝对路径并规范化（去掉 "." 和 ".."），避免不同工作目录下行为不一致
            Path parent = Paths.get(properties.getTessdataPath()).toAbsolutePath().normalize();
            Path dir = parent.resolve("tessdata");
            Files.createDirectories(dir);
            Path target = dir.resolve(TRAINED_DATA);
            // 仅在文件缺失或为空时解压，保证多次启动不会重复拷贝大文件
            if (!Files.exists(target) || Files.size(target) == 0) {
                try (InputStream in = getClass().getResourceAsStream("/tessdata/" + TRAINED_DATA)) {
                    if (in == null) {
                        throw new IOException("classpath 中未找到内置 " + TRAINED_DATA);
                    }
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
                log.info("已解压内置英文 OCR 模型到 {}", target);
            }
            this.tessdataParent = parent;
        } catch (IOException e) {
            throw new ApiException("OCR 模型初始化失败: " + e.getMessage(), e);
        }
    }

    /**
     * 识别图片文字，把词级结果聚合成行后返回。
     *
     * @param image 待识别的原图
     * @param lang  语言代码；为空时默认英文
     * @return 文本行列表，按阅读顺序（先上后下、先左后右）排列
     */
    @Override
    public List<OcrLine> recognize(BufferedImage image, String lang) {
        String language = lang == null || lang.isBlank() ? "eng" : lang.trim();
        validateLanguage(language);

        /*
         * 关键坑点记录：
         * Tess4J 的 setDatapath() 需要指向「直接包含 .traineddata 的目录」，
         * 也就是 <tessdataPath>/tessdata。若指错到父目录，Tesseract 会在 stderr
         * 打印 "Error opening data file .../tessdata/eng.traineddata"，
         * 随后 JNA 层抛出 java.lang.Error: Invalid memory access（注意是 Error 不是 Exception）。
         *
         * 因此这里先尝试正确路径；万一某个 Tess4J 版本的解析行为不同导致返回空结果，
         * 再退回父目录重试一次，兼容两种实现。
         */
        List<Word> words = recognizeWords(image, language, tessdataParent.resolve("tessdata").toString());
        if (words.isEmpty()) {
            // 兼容不同版本对 tessdata_prefix 的解析差异（备用数据路径）
            words = recognizeWords(image, language, tessdataParent.toString());
        }
        return groupIntoLines(words, language);
    }

    /**
     * 自动检测源语言并完成识别。
     *
     * <p><b>为什么用「多语言试跑 + 打分」而不是 Tesseract 的 OSD 脚本检测：</b>
     * OSD 依赖额外的 osd.traineddata，而且只能粗分 Latin/Han/Cyrillic 等文字体系，
     * 无法区分同属拉丁字母的英语/法语/德语。试跑打分的做法更直接可靠：
     * 哪种模型能把这张图识别得又多又准，就认为图片是哪种语言。</p>
     *
     * <p><b>评分公式（三个因子相乘）：</b></p>
     * <ol>
     *   <li>有效字符数：过滤掉纯标点后剩下的字母/数字/CJK 字符总数，越多越好；</li>
     *   <li>平均置信度：Tesseract 对每个词的打分（0~100），识别越确定越高；</li>
     *   <li>字符类型匹配度：英文模型看拉丁字母占比，中文模型看 CJK 占比，
     *       用英文模型硬识别中文往往得到一堆低置信度的拉丁乱码，此因子可有效排除。</li>
     * </ol>
     *
     * <p>只遍历「单一语言」候选（eng、chi_sim），跳过 eng+chi_sim 这类混合项，
     * 因为混合模式本身不用于语言判定。若胜出语言与试跑语言一致，直接复用那次
     * 的识别结果，不重复 OCR。</p>
     *
     * @param image 原图
     * @return 检测到的语言 + 该语言下的文本行
     */
    @Override
    public OcrDetection detectLanguage(BufferedImage image) {
        /*
         * 内存优化 P2-4：auto 检测只跑一次识别（旧实现按候选语言逐个试跑，
         * 一次请求创建多个原生识别会话）。混合模型 eng+chi_sim 能同时覆盖
         * 中英文；只有单一模型时用该模型。主体语言按识别文本的字符构成判定，
         * 与 PP-OCR 的检测口径一致（见 PpOcrService.detectLanguage）。
         */
        List<String> candidates = availableLanguages();
        String candidate;
        if (candidates.contains("eng+chi_sim")) {
            candidate = "eng+chi_sim";
        } else if (candidates.contains("chi_sim")) {
            candidate = "chi_sim";
        } else {
            candidate = "eng";
        }

        String datapath = tessdataParent.resolve("tessdata").toString();
        List<Word> words = recognizeWords(image, candidate, datapath);
        if (words.isEmpty()) {
            // 备用数据路径，兼容不同 Tess4J 版本
            words = recognizeWords(image, candidate, tessdataParent.toString());
        }
        String detected = dominantLanguage(words, candidate);
        List<OcrLine> lines = groupIntoLines(words, detected);
        log.info("自动检测源语言结果：{}（候选 {}，识别 {} 行）", detected, candidate, lines.size());
        return new OcrDetection(detected, lines);
    }

    /**
     * 按识别文本的字符构成判定主体语言（与 PP-OCR 口径一致）：
     * 出现 4 个以上 CJK 字符且拉丁字母不超过 CJK 的 6 倍，认为主体是中文。
     */
    private String dominantLanguage(List<Word> words, String candidate) {
        if (!candidate.contains("chi")) {
            // 只装了英文模型：没有 CJK 能力，维持 eng
            return "eng";
        }
        int cjk = 0;
        int latin = 0;
        for (Word word : words) {
            String text = word.getText() == null ? "" : word.getText();
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (isCjk(ch)) {
                    cjk++;
                } else if (Character.isLetter(ch) && ch < 0x80) {
                    latin++;
                }
            }
        }
        return (cjk >= 4 && latin <= cjk * 6) ? "chi_sim" : "eng";
    }

    /**
     * 判断字符是否属于 CJK（中日韩）统一表意文字区段。
     *
     * @param ch 待判断字符
     * @return true 表示是 CJK 字符
     */
    private boolean isCjk(char ch) {
        return ch >= 0x2E80 && ch <= 0x9FFF;
    }

    /**
     * 用指定的数据路径调用 Tesseract 原生接口，取回词级识别结果。
     *
     * <p>内存优化 P2-4：使用进程级单例（见字段注释），synchronized 串行化避免
     * 并发下原生识别状态互相干扰。</p>
     *
     * <p><b>为什么 catch 的是 Throwable 而不是 Exception：</b>JNA 在原生层
     * 初始化失败时抛的是 {@code java.lang.Error}，它不属于 Exception 体系。
     * 若只捕获 Exception，错误会直接穿透到全局异常处理器，
     * 备用数据路径根本没有机会执行。</p>
     *
     * @param image    原图
     * @param language 语言代码
     * @param datapath 模型数据目录
     * @return 词列表；识别失败时返回空列表（交由调用方尝试备用路径）
     */
    private List<Word> recognizeWords(BufferedImage image, String language, String datapath) {
        synchronized (tesseract) {
            try {
                tesseract.setDatapath(datapath);
                tesseract.setLanguage(language);
                tesseract.setPageSegMode(properties.getOcrPsm());
                // RIL_WORD 表示迭代到「词」级别，这样每个结果都带独立的边界框
                List<Word> words = tesseract.getWords(image, ITessAPI.TessPageIteratorLevel.RIL_WORD);
                return words == null ? List.of() : words;
            } catch (Throwable e) {
                // JNA 初始化失败时抛的是 java.lang.Error，必须捕获才能尝试备用路径
                log.debug("OCR 尝试 datapath={} 失败: {}", datapath, e.getMessage());
                return List.of();
            }
        }
    }

    /**
     * 扫描磁盘上实际存在的模型文件，返回可用语言。
     *
     * <p>这是「配置驱动 UI」的关键：不写死语言列表，而是以文件系统的真实状态为准。</p>
     *
     * @return 可用语言代码列表；若英文模型就绪则至少包含 "eng"
     */
    @Override
    public List<String> availableLanguages() {
        List<String> langs = new ArrayList<>();
        Path dir = tessdataParent.resolve("tessdata");
        if (Files.exists(dir.resolve(TRAINED_DATA))) {
            langs.add("eng");
        }
        // 中文模型需用户自行放入，检测到才开放
        if (Files.exists(dir.resolve("chi_sim.traineddata"))) {
            langs.add("chi_sim");
            if (langs.contains("eng")) {
                // 两种语言都在时才提供混合模式
                langs.add("eng+chi_sim");
            }
        }
        return langs;
    }

    /**
     * 校验语言代码是否合法、对应模型是否已安装。
     *
     * <p>做两层校验：先在白名单里挡掉非法字符串，再逐个检查
     * {@code <lang>.traineddata} 文件是否真实存在。对中文缺失的情况给出
     * 明确的操作指引（告诉用户把文件放到哪个目录），而不是抛一个含糊的原生错误。</p>
     *
     * @param language 形如 eng / chi_sim / eng+chi_sim 的语言代码
     * @throws ApiException 语言不受支持或模型文件缺失时抛出
     */
    private void validateLanguage(String language) {
        if (!SUPPORTED.contains(language)) {
            throw new ApiException("不支持的 OCR 语言: " + language);
        }
        // 混合语言用 + 连接，拆开后逐个检查模型文件
        String[] parts = language.split("\\+");
        for (String part : parts) {
            if (!Files.exists(tessdataParent.resolve("tessdata").resolve(part + ".traineddata"))) {
                String hint = "chi_sim".equals(part)
                        ? "请把 chi_sim.traineddata 放到 " + tessdataParent.resolve("tessdata")
                        : "缺少 OCR 模型 " + part + ".traineddata";
                throw new ApiException(hint);
            }
        }
    }

    /**
     * 把词级识别结果聚合成文本行。
     *
     * <p><b>算法思路：</b></p>
     * <ol>
     *   <li>先做清洗：丢掉纯标点/空白的词（用正则要求至少含一个字母或数字），
     *       以及边界框过小的噪声；</li>
     *   <li>按纵坐标（中心 Y）排序，然后顺序扫描：若某词与某个已有「行桶」的中心 Y
     *       差距在容差内，就归入该行，否则新建一个行桶。容差取
     *       {@code max(9, 0.8 * 词高)}，用相对高度而非固定值，能同时适配大标题和小字；</li>
     *   <li>每个行桶内部再按横坐标排序，拼出整行文本，并用 {@code Rectangle.union}
     *       求出能包住所有词的外接矩形；</li>
     *   <li>最后按左上角坐标全局排序，保证输出顺序符合人的阅读习惯。</li>
     * </ol>
     *
     * <p>拼接符按语言区分：中文词之间不加空格，英文加空格，避免译文出现多余空格。</p>
     *
     * @param words    词级识别结果
     * @param language 语言代码，用于决定拼接符
     * @return 聚合后的文本行列表
     */
    private List<OcrLine> groupIntoLines(List<Word> words, String language) {
        // 中文按字切词，拼接时不应插入空格；英文需要空格还原语义
        String joiner = language.contains("chi") ? "" : " ";
        List<Candidate> candidates = new ArrayList<>();

        // 第 1 步：清洗噪声词
        for (Word word : words) {
            String text = word.getText() == null ? "" : word.getText().trim();
            // \\p{L}\\p{N} 分别匹配任意语言字母和数字，过滤掉单独的分隔符等
            if (!text.matches(".*[\\p{L}\\p{N}].*")) {
                continue;
            }
            Rectangle box = word.getBoundingBox();
            if (box == null || box.width < 2 || box.height < 2) {
                continue;
            }
            candidates.add(new Candidate(text, box));
        }

        // 第 2 步：按中心 Y 排序后，用「行桶」按纵坐标聚类
        candidates.sort(Comparator.comparingDouble(c -> c.centerY()));
        List<LineBucket> buckets = new ArrayList<>();
        for (Candidate c : candidates) {
            LineBucket best = null;
            double bestDelta = Double.MAX_VALUE;
            for (LineBucket b : buckets) {
                double delta = Math.abs(c.centerY() - b.centerY);
                // 容差与字高相关：字号越大允许的行内偏移越大
                double tolerance = Math.max(9, 0.8 * Math.max(c.box.height, b.avgHeight));
                if (delta <= tolerance && delta < bestDelta) {
                    best = b;
                    bestDelta = delta;
                }
            }
            if (best == null) {
                best = new LineBucket();
                buckets.add(best);
            }
            best.add(c);
        }

        // 第 3 步：每行内按 X 排序，拼接文本并计算外接矩形
        List<OcrLine> lines = new ArrayList<>();
        for (LineBucket bucket : buckets) {
            bucket.words.sort(Comparator.comparingInt(c -> c.box.x));
            StringBuilder text = new StringBuilder();
            List<Rectangle> boxes = new ArrayList<>();
            for (Candidate c : bucket.words) {
                if (text.length() > 0) {
                    text.append(joiner);
                }
                text.append(c.text);
                boxes.add(c.box);
            }
            // 从第 1 个框开始不断求并集，得到刚好包住整行的矩形
            Rectangle union = boxes.get(0);
            for (int i = 1; i < boxes.size(); i++) {
                union = union.union(boxes.get(i));
            }
            lines.add(new OcrLine(text.toString(), union, boxes));
        }

        // 第 4 步：全局按阅读顺序排序（先上后下，同一行内先左后右）
        lines.sort(Comparator.comparingInt((OcrLine l) -> l.getBounds().y)
                .thenComparingInt(l -> l.getBounds().x));
        return lines;
    }

    /**
     * 一个待归类的词：文本 + 边界框。
     *
     * @param text 词文本
     * @param box  词的边界框
     */
    private record Candidate(String text, Rectangle box) {
        /**
         * @return 该词边界框的垂直中心点，用于行聚类
         */
        double centerY() {
            return box.y + box.height / 2.0;
        }
    }

    /**
     * 「行桶]：存放被认为属于同一行的所有词。
     *
     * <p>centerY 与 avgHeight 采用<em>增量移动平均</em>更新：
     * 每加入一个新词，就把这两个值往新词的方向挪 {@code 1/n}。
     * 这样行中心会随词数增加逐渐稳定，比固定取第一个词的位置更鲁棒
     * （例如倾斜文本中，行中心会自然落在中间位置）。</p>
     */
    private static class LineBucket {
        /** 归入本行的所有词。 */
        private final List<Candidate> words = new ArrayList<>();
        /** 本行的当前中心 Y（移动平均）。 */
        private double centerY;
        /** 本行的当前平均字高（移动平均）。 */
        private double avgHeight;

        /**
         * 把一个词并入本行，同时更新中心 Y 和平均字高的移动平均值。
         *
         * @param c 待并入的词
         */
        void add(Candidate c) {
            words.add(c);
            // 第 n 个词加入时，新值占 1/n，历史值占 (n-1)/n
            double ratio = 1.0 / words.size();
            centerY = centerY * (1 - ratio) + c.centerY() * ratio;
            avgHeight = avgHeight * (1 - ratio) + c.box.height * ratio;
        }
    }
}
