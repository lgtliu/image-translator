package com.example.demo.service;

import com.example.demo.config.AppProperties;
import com.example.demo.config.TranslationProperties;
import com.example.demo.exception.ApiException;
import com.example.demo.layout.BlockRole;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.OcrBlock;
import com.example.demo.model.OcrDetection;
import com.example.demo.model.OcrLine;
import com.example.demo.model.EditInfo;
import com.example.demo.model.TranslatedLine;
import com.example.demo.model.TranslateResponse;
import com.example.demo.model.TranslationOutcome;
import com.example.demo.translate.TranslationUnit;
import com.example.demo.translate.TranslationValidator;import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.function.BooleanSupplier;

/**
 * 图片翻译主流程编排器（Facade 门面）。
 *
 * <p>把整件事串成一条流水线，是控制器与三个专业服务之间的唯一入口：</p>
 * <pre>
 *   上传的 MultipartFile
 *        │  readImage()：解码为 BufferedImage
 *        ▼
 *   OcrService.recognize() / detectLanguage()
 *                                   —— 找出文字行和坐标（auto 时自动检测源语言）
 *        ▼
 *   TranslationService.translate()  —— 逐行翻译（内部自动选择模型/词典）
 *        ▼
 *   ImageRenderService.render()     —— 擦除原文、绘制译文
 *        ▼
 *   ResultImageStore                —— 结果 PNG 编码一次入库，响应带下载地址（P0-3）
 * </pre>
 *
 * <p>这样控制器的代码非常薄（只做参数转发），业务逻辑集中在本类中，
 * 便于维护、测试和复用。</p>
 */
@Service
public class ImageTranslationPipeline {

    private static final Logger log = LoggerFactory.getLogger(ImageTranslationPipeline.class);

    /** OCR 服务，通过接口注入，便于将来替换实现。 */
    private final OcrService ocrService;
    /** 翻译服务，实际注入的是带降级能力的 SmartTranslationService。 */
    private final TranslationService translationService;
    /** 图片回写服务。 */
    private final ImageRenderService renderService;
    /** 版面引擎：translate.units 开启时做逐块语言判定（P1-01）。 */
    private final LayoutEngine layoutEngine;
    /** 译文回检器（方案 3.5 / S10）。 */
    private final TranslationValidator translationValidator;
    /** 翻译配置（translate.units 开关）。 */
    private final TranslationProperties translationProperties;
    /** 应用级配置：输入尺寸上限与并发闸门参数（内存优化 P0-1 / P0-4）。 */
    private final AppProperties appProperties;
    /** 结果图仓库：响应只带下载地址，不再内嵌 Base64 Data URL（P0-3）。 */
    private final ResultImageStore resultImageStore;
    /** 可编辑会话仓库：保存擦除后的底图与文本块，供用户改词、改字号后重绘。 */
    private final com.example.demo.edit.EditSessionStore editSessionStore;

    /** 并发闸门：进入闸门的票据（并发 + 排队），超出直接 429。 */
    private final Semaphore entrySlots;
    /** 并发闸门：真正执行流水线的票据，获取不到就排队等待。 */
    private final Semaphore workSlots;
    /** P1-4：渲染并发闸门，与翻译并发解耦。 */
    private final Semaphore renderSlots;

    public ImageTranslationPipeline(OcrService ocrService,
                                    TranslationService translationService,
                                    ImageRenderService renderService,
                                    LayoutEngine layoutEngine,
                                    TranslationValidator translationValidator,
                                    TranslationProperties translationProperties,
                                    ResultImageStore resultImageStore,
                                    AppProperties appProperties,
                                    com.example.demo.edit.EditSessionStore editSessionStore) {
        this.ocrService = ocrService;
        this.translationService = translationService;
        this.renderService = renderService;
        this.layoutEngine = layoutEngine;
        this.translationValidator = translationValidator;
        this.translationProperties = translationProperties;
        this.resultImageStore = resultImageStore;
        this.appProperties = appProperties;
        this.editSessionStore = editSessionStore;
        this.entrySlots = new Semaphore(
                Math.max(1, appProperties.getTranslateMaxConcurrent()
                        + Math.max(0, appProperties.getTranslateMaxQueued())));
        this.workSlots = new Semaphore(Math.max(1, appProperties.getTranslateMaxConcurrent()));
        this.renderSlots = new Semaphore(Math.max(1, appProperties.getRenderMaxConcurrent()));
    }

    /**
     * 执行完整的图片翻译流程（同步入口，行为与旧版一致）。
     *
     * @param file       前端上传的图片文件
     * @param sourceLang 源语言代码；传入 {@code auto} 或留空时自动检测图片文字语言
     * @param targetLang 目标语言代码，为空时默认简体中文（zh-CN）
     * @return 包含结果图片、翻译明细、引擎信息和用户提示的完整响应
     * @throws ApiException 文件为空、图片格式不支持或编解码失败时抛出
     */
    public TranslateResponse translate(MultipartFile file, String sourceLang, String targetLang) {
        return translate(file, sourceLang, targetLang, null, null);
    }

    /**
     * 执行完整的图片翻译流程（带阶段进度与取消检查，方案 3.6 / S11）。
     *
     * <p>同步接口与异步任务共用同一套阶段实现：任务模式下由
     * {@code TranslationJobService} 传入进度回调与取消探针，
     * 在阶段边界上报进度（百分比权重见方案表2），取消则抛出 409。</p>
     *
     * @param file       前端上传的图片文件
     * @param sourceLang 源语言代码；auto 或留空时自动检测
     * @param targetLang 目标语言代码，为空时默认 zh-CN
     * @param progress   阶段进度回调（阶段名、百分比），可为 null
     * @param cancelled  取消探针，返回 true 时中断流程，可为 null
     * @return 完整响应，含 warnings / needsReview / timings（方案表5）
     * @throws ApiException 文件类 400、用户取消 409、编解码失败 500 时抛出
     */
    public TranslateResponse translate(MultipartFile file, String sourceLang, String targetLang,
                                       ProgressListener progress, BooleanSupplier cancelled) {
        /*
         * P0-4 并发闸门：峰值随并发线性增长是 OOM 的主因（两个 24MP 请求就是
         * 1.3GB+ 堆压力）。并发 2 个、排队 4 个，超出直接 429，
         * 把「峰值 × 并发」变成「常数 × 并发上限」。
         */
        if (!entrySlots.tryAcquire()) {
            throw new ApiException("当前翻译请求较多，请稍后再试", 429);
        }
        try {
            boolean acquired = false;
            try {
                workSlots.acquire();
                acquired = true;
                return doTranslate(file, sourceLang, targetLang, progress, cancelled);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiException("翻译请求被中断", 409);
            } finally {
                if (acquired) {
                    workSlots.release();
                }
            }
        } finally {
            entrySlots.release();
        }
    }

    /** 流水线主体（在并发闸门内执行）。 */
    private TranslateResponse doTranslate(MultipartFile file, String sourceLang, String targetLang,
                                          ProgressListener progress, BooleanSupplier cancelled) {
        // 参数校验：早点失败，避免下游服务收到空输入
        if (file == null || file.isEmpty()) {
            throw new ApiException("请选择要翻译的图片");
        }
        // 默认走自动检测：留空或显式传 auto 都视为自动模式
        String requestedSource = sourceLang == null || sourceLang.isBlank() ? "auto" : sourceLang.trim();
        boolean autoDetect = "auto".equalsIgnoreCase(requestedSource);
        String target = targetLang == null || targetLang.isBlank() ? "zh-CN" : targetLang.trim();

        List<String> warnings = new ArrayList<>();   // 汇总给用户的可复核告警
        Map<String, Long> timings = new LinkedHashMap<>();  // 各阶段耗时（毫秒）
        long stageStart = System.currentTimeMillis();

        // 第 1 步：把上传流解码成内存图片（DECODE）
        BufferedImage sourceImage = readImage(file);
        timings.put("DECODE", System.currentTimeMillis() - stageStart);
        report(progress, "DECODE", 5);
        checkCancelled(cancelled);

        // 第 2 步：OCR 识别（LAYOUT）。auto 模式下先检测语言并复用检测结果，避免二次识别
        stageStart = System.currentTimeMillis();
        report(progress, "LAYOUT", 10);
        List<OcrLine> lines;
        String source;      // 实际采用的语言代码，供翻译服务构造提示词
        String detectedLabel = null; // 自动检测时展示给用户的可读名称
        int[] photoSkippedOut = new int[1];
        if (autoDetect) {
            OcrDetection detection = ocrService.detectLanguage(sourceImage, photoSkippedOut);
            source = detection.language();
            lines = detection.lines();
            detectedLabel = labelFor(source);
            log.info("自动检测源语言：{}，耗时 {}ms", detectedLabel, System.currentTimeMillis() - stageStart);
        } else {
            source = requestedSource;
            lines = ocrService.recognize(sourceImage, source, photoSkippedOut);
            log.info("OCR 完成：{} 行（照片区跳过 {}），耗时 {}ms", lines.size(), photoSkippedOut[0],
                    System.currentTimeMillis() - stageStart);
        }
        timings.put("LAYOUT", System.currentTimeMillis() - stageStart);
        report(progress, "LAYOUT", 45);
        checkCancelled(cancelled);

        // 第 3 步：把识别出的整行文本批量送去翻译
        List<String> originals = lines.stream().map(OcrLine::getText).toList();

        /*
         * 方案 3.4 / 3.5（translate.units 开启）：
         * 1) 逐块语言判定：与目标语言相同的块直接跳过（保留原像素），
         *    混排图不再整图一刀切（P1-01）；
         * 2) 翻译后逐条回检（S10）：告警项译文置空，宁可不画也不画错。
         */
        stageStart = System.currentTimeMillis();
        report(progress, "TRANSLATE", 50);
        List<String> translations;
        String engineName;
        if (translationProperties.isUnits() && !lines.isEmpty()) {
            boolean targetIsZh = target.toLowerCase().startsWith("zh");
            List<LayoutEngine.BlockGroup> groups =
                    layoutEngine.group(lines, sourceImage.getHeight());
            // 与目标同语言的行：译文预置为原文（isNoOp 会自动跳过擦除与绘制）
            java.util.Set<Integer> sameLangLines = new java.util.HashSet<>();
            java.util.Set<String> blockLangs = new java.util.HashSet<>();
            for (LayoutEngine.BlockGroup group : groups) {
                OcrBlock block = group.block();
                blockLangs.add(block.sourceLang());
                if (targetIsZh && "chi_sim".equals(block.sourceLang())) {
                    sameLangLines.addAll(group.lineIndexes());
                } else if (!targetIsZh && "eng".equals(block.sourceLang())
                        && target.toLowerCase().startsWith("en")) {
                    sameLangLines.addAll(group.lineIndexes());
                }
            }
            // 混排图：自动检测展示「中英混排」而非单一语言
            if (detectedLabel != null && blockLangs.size() > 1) {
                detectedLabel = "中英混排";
                source = "eng+chi_sim";
            }
            List<String> toTranslate = new ArrayList<>();
            List<Integer> translateIndexes = new ArrayList<>();
            for (int i = 0; i < originals.size(); i++) {
                if (!sameLangLines.contains(i)) {
                    toTranslate.add(originals.get(i));
                    translateIndexes.add(i);
                }
            }
            translations = new ArrayList<>(originals);      // 默认原样保留
            engineName = "skip-same-language";
            if (!toTranslate.isEmpty()) {
                TranslationOutcome outcome = translationService.translate(toTranslate, source, target);
                engineName = outcome.engine();
                List<String> partial = dropMeaningless(toTranslate, outcome.translations());
                // 译文回检（S10）：长度/术语/未翻译告警项置空，保留原文不绘制
                List<TranslationUnit> units = new ArrayList<>();
                for (int k = 0; k < translateIndexes.size(); k++) {
                    units.add(toUnit(lines.get(translateIndexes.get(k)), k, target));
                }
                List<String> validatorWarnings = translationValidator.validate(units, partial, target);
                warnings.addAll(validatorWarnings);
                // S10：未翻译的译文置空（保留原像素，宁可不画也不画错）；
                // 术语不达标的改成直接采用术语表建议（丢掉整段才是最差的结果）；
                // 长度类告警不置空，由槽位字号封顶与省略号兜底（方案 3.3 / S10）
                for (String warning : validatorWarnings) {
                    int unitIndex = warning.indexOf(':') > 1
                            ? Integer.parseInt(warning.substring(1, warning.indexOf(':'))) : -1;
                    if (warning.endsWith(":untranslated")) {
                        /*
                         * 模型把固定搭配原样吐回来（us: Secret Santa）时同样有术语兜底，
                         * 否则整行留英文；没有术语可依时才置空保留原像素。
                         */
                        String text = unitIndex >= 0 && unitIndex < translateIndexes.size()
                                ? lines.get(translateIndexes.get(unitIndex)).getText() : null;
                        String suggestion = text == null ? null
                                : TranslationGlossary.suggestion(TranslationGlossary.match(text));
                        if (suggestion != null && unitIndex >= 0) {
                            partial.set(unitIndex, suggestion);
                            log.info("译文未翻译，改用术语表建议译法：{} -> {}", warning, suggestion);
                        } else {
                            if (unitIndex >= 0) partial.set(unitIndex, "");
                            log.info("译文回检不通过，置空保留原文：{}", warning);
                        }
                    } else if (warning.endsWith(":glossary") && unitIndex >= 0
                            && unitIndex < translateIndexes.size()) {
                        String text = lines.get(translateIndexes.get(unitIndex)).getText();
                        String term = TranslationGlossary.match(text);
                        String suggestion = TranslationGlossary.suggestion(term);
                        if (suggestion != null) partial.set(unitIndex, suggestion);
                        log.info("译文未按术语表，改用建议译法：{} -> {}", warning, suggestion);
                    } else if (warning.endsWith(":empty") && unitIndex >= 0
                            && unitIndex < translateIndexes.size()) {
                        /*
                         * 模型偶尔对固定搭配直接返回空串（如 Secret Santa），术语表有建议译法时
                         * 兜底用建议译法，否则该胶囊会一直留英文——用户看到的「有的词没翻」。
                         */
                        String text = lines.get(translateIndexes.get(unitIndex)).getText();
                        String suggestion = TranslationGlossary.suggestion(TranslationGlossary.match(text));
                        if (suggestion != null) {
                            partial.set(unitIndex, suggestion);
                            log.info("译文为空，改用术语表建议译法：{} -> {}", warning, suggestion);
                        } else {
                            log.info("译文回检告警：{}", warning);
                        }
                    } else {
                        log.info("译文回检告警：{}", warning);
                    }
                }
                for (int k = 0; k < translateIndexes.size(); k++) {
                    translations.set(translateIndexes.get(k), partial.get(k));
                }
            }
            if (!sameLangLines.isEmpty()) {
                log.info("逐块语言判定：{} 行与目标语言相同，跳过翻译（保留原像素）",
                        sameLangLines.size());
            }
        } else {
            TranslationOutcome outcome = translationService.translate(originals, source, target);
            engineName = outcome.engine();
            translations = dropMeaningless(originals, outcome.translations());
            if (translationProperties.isUnits()) {
                // 空列表场景仍做回检，保证口径一致
                List<TranslationUnit> units = new ArrayList<>();
                for (int i = 0; i < lines.size(); i++) {
                    units.add(toUnit(lines.get(i), i, target));
                }
                List<String> validatorWarnings = translationValidator.validate(units, translations, target);
                warnings.addAll(validatorWarnings);
                for (String warning : validatorWarnings) {
                    log.info("译文回检告警：{}", warning);
                }
            }
        }
        // 回写校验（P0-02）：原文=译文且无实际语义的短串不回写
        trimSplitDuplication(lines, translations);
        timings.put("TRANSLATE", System.currentTimeMillis() - stageStart);
        report(progress, "TRANSLATE", 65);
        checkCancelled(cancelled);

        // 第 3.5 步：译文与原文等价的行不擦不画（P2-01 扩展，防「擦完重写原文」毁图）
        List<Rectangle> protectedBoxes = new ArrayList<>();
        for (int i = 0; i < lines.size() && i < translations.size(); i++) {
            if (isNoOp(lines.get(i).getText(), translations.get(i), target)) {
                /*
                 * 第六批：noop 行是「原像素零损耗」承诺的载体，但它的框对擦除器
                 * 不可见——邻近行的擦除框（6px 外扩 + 漏检半行扩展）会伸进来把
                 * noop 区域一并擦掉。典型实测：PP-OCR 把「货号/202273」两行检出成
                 * 一个大框（rec 只认出「货号」），擦除按大框整片平涂，把 noop 的
                 * 「202273」擦掉大半（详情-24 值行只剩「73」）。这里把 noop 框
                 * 交给渲染端做擦除减法。
                 */
                Rectangle pb = lines.get(i).getBounds();
                protectedBoxes.add(new Rectangle(pb.x - 2, pb.y - 2, pb.width + 4, pb.height + 4));
            }
        }
        List<OcrLine> renderLines = new ArrayList<>();
        List<String> renderTexts = new ArrayList<>();
        int hallucinationSkips = 0;
        for (int i = 0; i < lines.size() && i < translations.size(); i++) {
            if (isNoOp(lines.get(i).getText(), translations.get(i), target)) {
                continue;
            }
            /*
             * 与 noop 保护区高度重叠的非 noop 行：同一物理文字的另一种 OCR 解读
             * （如「205 mm」标注被幻觉识别成「良轰调」，拼音译文必然非 noop）。
             * 放行会在擦除减法后留下零擦除块，门禁按 100% 残留误报损伤
             * （详情-11 实测）；直接丢弃——原像素由保护区守护。
             */
            if (overlapsProtected(lines.get(i).getBounds(), protectedBoxes)) {
                hallucinationSkips++;
                log.info("丢弃与保护区重叠的行：{} @ {}", lines.get(i).getText(), lines.get(i).getBounds());
                continue;
            }
            renderLines.add(lines.get(i));
            renderTexts.add(translations.get(i));
        }
        if (renderLines.size() < lines.size()) {
            log.info("跳过未产生译文的行（保留原像素）：{} / {}（其中幻觉重叠 {}）",
                    lines.size() - renderLines.size(), lines.size(), hallucinationSkips);
        }

        // 第 4 步：把译文回写到图片上（INPAINT + RENDER，使用同一个 sourceImage，位置信息才对得上）
        stageStart = System.currentTimeMillis();
        report(progress, "INPAINT", 70);
        ImageRenderService.EditableOutcome outcome;
        try {
            renderSlots.acquire();
            try {
                outcome = renderService.renderEditable(sourceImage, renderLines, renderTexts,
                        target, protectedBoxes);
            } finally {
                renderSlots.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException("渲染被中断", e, 409);
        }
        BufferedImage result = outcome.image();
        // 擦除门禁告警透传（方案 3.2）：「3 处擦除需复核」等提示由此进入响应
        warnings.addAll(outcome.warnings());
        long renderMs = System.currentTimeMillis() - stageStart;
        timings.put("RENDER", renderMs);
        if (appProperties.getRenderBudgetMs() > 0 && renderMs > appProperties.getRenderBudgetMs()) {
            warnings.add("render:budget@" + renderMs + "ms");
            log.warn("RENDER 超出预算：{}ms > {}ms", renderMs, appProperties.getRenderBudgetMs());
        }
        report(progress, "RENDER", 90);
        checkCancelled(cancelled);

        // 第 5 步：组装逐行明细，把 OCR 的坐标一并返回前端
        List<TranslatedLine> details = new ArrayList<>();
        int count = Math.min(lines.size(), translations.size());
        int noopCount = 0;
        int noiseCount = 0;
        int translatedCount = 0;
        for (int i = 0; i < count; i++) {
            Rectangle box = lines.get(i).getBounds();
            String original = originals.get(i);
            String translated = translations.get(i);
            String ignoredReason = null;
            if (isNoOp(original, translated, target)) {
                ignoredReason = "noop";
                noopCount++;
            } else if (overlapsProtected(box, protectedBoxes)) {
                ignoredReason = "noise";
                noiseCount++;
            } else if (translated != null && !translated.isBlank()) {
                translatedCount++;
            }
            details.add(new TranslatedLine(original, translated,
                    box.x, box.y, box.width, box.height,
                    lines.get(i).getConfidence(), ignoredReason));
        }
        Map<String, Integer> stats = new java.util.LinkedHashMap<>();
        stats.put("lines", details.size());
        stats.put("translated", translatedCount);
        stats.put("noop", noopCount);
        stats.put("photoSkipped", photoSkippedOut[0]);
        stats.put("erased", outcome.blocks().size());
        stats.put("skipped", outcome.skipCount());
        stats.put("noText", details.isEmpty() ? 1 : 0);
        stats.put("noise", noiseCount);

        /*
         * 生成面向用户的提示信息：
         * 1. 一行都没识别出来 —— 提示换更清晰的图片或调整语言；
         * 2. 检测到画面损伤 —— 明确告知损伤处数，明细在 damage 字段；
         * 3. 只有擦除门禁告警 —— 告知需要复核的残留处数；
         * 4. 引擎标识以 demo 开头 —— 说明走了降级词典；
         * 5. 正常 —— 简短的「翻译完成」。
         */
        com.example.demo.model.DamageReport damage = outcome.damage();
        String message;
        if (details.isEmpty()) {
            message = "未识别到文字，请尝试更清晰的图片或调整语言设置";
        } else if (damage.damaged()) {
            message = "翻译完成，检测到 " + damage.issues().size() + " 处画面损伤（残留/补丁/越界），请复核";
        } else if (!outcome.warnings().isEmpty()) {
            message = "翻译完成，" + outcome.warnings().size() + " 处擦除残留需复核";
        } else if (engineName.startsWith("demo")) {
            message = "本地模型未连接，已使用内置示例词典（部分词条可能未翻译）";
        } else {
            message = "翻译完成";
        }

        report(progress, "ENCODE", 98);
        /*
         * P0-3：结果图 PNG 只编码一次存入仓库，响应体只带下载地址。
         * 旧实现（Data URL）让同一张图在堆里出现 PNG 字节、Base64 字符串、
         * JSON 序列化缓冲共 3 份；现在只剩仓库里的 1 份字节。
         */
        TranslateResponse response;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(result, "png", out);
            String resultId = resultImageStore.put(out.toByteArray());

            /*
             * 可编辑会话：把「擦除后未写字的底图」与逐块绘制参数存起来。
             * 用户改词、改字号时，服务端在这张底图上整体重画——
             * 结果图不是烧死的像素，任何一次修改都能重新导出。
             */
            EditInfo editInfo = null;
            if (!outcome.blocks().isEmpty()) {
                ByteArrayOutputStream baseOut = new ByteArrayOutputStream();
                ImageIO.write(outcome.base(), "png", baseOut);
                com.example.demo.edit.EditSessionStore.Session session = editSessionStore.create(
                        baseOut.toByteArray(), result.getWidth(), result.getHeight(), target,
                        outcome.blocks());
                editInfo = new EditInfo(session.id(), "/api/edits/" + session.id() + "/base",
                        result.getWidth(), result.getHeight(), target, outcome.blocks());
            }
            boolean needsReview = !outcome.warnings().isEmpty() || damage.damaged();
            String status = details.isEmpty() ? "no_text" : (needsReview ? "partial" : "ok");
            String engineLabel = translationService.engineLabel();
            if (engineLabel == null || engineLabel.isBlank()) {
                engineLabel = engineName;
            }
            response = new TranslateResponse(resultImageStore.url(resultId), details, engineName,
                    source, target, message, detectedLabel,
                    List.copyOf(warnings), needsReview,
                    timings, editInfo, damage, stats, status, engineLabel);
        } catch (IOException e) {
            throw new ApiException("生成结果图片失败: " + e.getMessage(), e);
        }
        report(progress, "ENCODE", 100);
        return response;
    }

    /**
     * 术语被 OCR 拆成相邻两行时，模型会给两行都输出整句（「全世界最凑合的人」+「的人」），
     * 画出来就是同一条标语重复一次。这里把前一行尾部的重复片段切掉，
     * 让两行连起来只读一次（「全世界最凑合」+「的人」）。
     *
     * <p>只在两行纵向紧邻、且后一行译文正好是前一行译文的结尾时才动手，
     * 避免把「惊喜」这类正常重复词误伤。</p>
     */
    private void trimSplitDuplication(List<OcrLine> lines, List<String> translations) {
        for (int i = 0; i < lines.size(); i++) {
            String a = i < translations.size() ? translations.get(i) : null;
            if (a == null || a.isBlank()) {
                continue;
            }
            // OCR 的行序未必等于视觉上下相邻（同级文本会穿插），所以往后看两行，再按几何距离判定
            for (int j = i + 1; j < Math.min(lines.size(), i + 3) && j < translations.size(); j++) {
                String b = translations.get(j);
                if (b == null || b.isBlank() || a.length() <= b.length() || !a.endsWith(b)) {
                    continue;
                }
                Rectangle r1 = lines.get(i).getBounds();
                Rectangle r2 = lines.get(j).getBounds();
                int gap = r2.y - (r1.y + r1.height);
                if (gap > Math.max(r1.height, r2.height) * 0.6) {
                    continue;
                }
                translations.set(i, a.substring(0, a.length() - b.length()));
                log.info("译文跨行重复已裁除：{} -> {}（下一行保留 {}）", a, translations.get(i), b);
                break;
            }
        }
    }

    /**
     * 阶段进度回调（方案 S11）：任务模式下由 TranslationJobService 桥接到 Job。
     */
    @FunctionalInterface
    public interface ProgressListener {
        /**
         * @param stage   阶段名：DECODE / LAYOUT / TRANSLATE / INPAINT / RENDER / ENCODE
         * @param percent 总进度百分比 0~100
         */
        void onProgress(String stage, int percent);
    }

    /** 上报进度；回调为 null 时（同步旧路径）忽略。 */
    private void report(ProgressListener listener, String stage, int percent) {
        if (listener != null) {
            listener.onProgress(stage, percent);
        }
    }

    /** 任务被用户取消时中断流水线（在阶段边界检查）。 */
    private void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled != null && cancelled.getAsBoolean()) {
            throw new ApiException("任务已取消", 409);
        }
    }

    /**
     * 把 OCR 行构造成结构化翻译单元（S9）：
     * maxCharsPerLine ≈ 行框宽 / 估算字形高（中文按方块字近似），
     * maxLines ≈ 行框高 / (字形高×1.25)。
     */
    private TranslationUnit toUnit(OcrLine line, int index, String targetLang) {
        Rectangle box = line.getBounds();
        /*
         * P1-3：按目标语言修正字宽系数。中文方块字约为行高 1.0，英文约 0.52；
         * 旧值 0.62 对英文高估约 1.5 倍，导致 too-long 告警泛滥。
         */
        float ratio = charWidthRatio(targetLang);
        float glyph = Math.max(8f, box.height * ratio);
        int maxChars = Math.max(2, (int) Math.floor(box.width / glyph * 1.1f));
        int maxLines = Math.max(1, (int) Math.floor(box.height / (glyph * 1.25f)));
        return new TranslationUnit("u" + index, BlockRole.BODY, line.getText(), maxChars, maxLines);
    }

    /** 目标语言单字符宽度相对行高的比例，用于估算一行能容多少字符。 */
    private static float charWidthRatio(String targetLang) {
        if (targetLang == null) return 0.62f;
        String lower = targetLang.toLowerCase();
        if (lower.startsWith("zh")) return 1.0f;
        if (lower.startsWith("ja")) return 0.95f;
        if (lower.startsWith("ko")) return 0.9f;
        if (lower.startsWith("ru") || lower.startsWith("de") || lower.startsWith("fr")
                || lower.startsWith("en")) return 0.58f;
        return 0.62f;
    }

    /**
     * 回写校验（P0-02 幻觉过滤最后一道）。
     *
     * <p>OCR 在原图空白处识别出的 R1M 这类短串，模型通常原样返回，
     * 于是「原文=译文」的白字被画到图上。这里把「译文与原文相同、长度不超过 4、
     * 且只是大写字母/数字」的条目置空，下游渲染会跳过空串。</p>
     *
     * @param originals    OCR 原文列表
     * @param translations 模型译文列表
     * @return 清洗后的译文列表（长度与入参一致）
     */
    private List<String> dropMeaningless(List<String> originals, List<String> translations) {
        List<String> result = new ArrayList<>(translations);
        int count = Math.min(originals.size(), result.size());
        for (int i = 0; i < count; i++) {
            String original = originals.get(i);
            String translated = result.get(i);
            String a = original == null ? "" : original.replaceAll("\\s+", "").toLowerCase();
            String b = translated == null ? "" : translated.replaceAll("\\s+", "");
            if (a.isEmpty() || b.isEmpty() || !a.equals(b.toLowerCase()) || b.length() > 4) {
                continue;
            }
            boolean onlyAbbreviation = b.chars().allMatch(c ->
                    Character.isUpperCase(c) || Character.isDigit(c) || c == '-' || c == '_' || c == '/');
            if (onlyAbbreviation) {
                log.info("丢弃无意义回写：原文与译文相同且无实际语义「{}」", original);
                result.set(i, "");
            }
        }
        return result;
    }

    /**
     * 判断这一行是否「不需要回写」。
     *
     * <p>译文为空（含已被过滤的短串）或译文与原文只差空白/大小写时，说明这一行
     * 没有真正被翻译（典型情形：云端超时后降级到示例词典，原样返回中文）。
     * 此时若仍执行「擦原文 + 写译文」，浅色背景上会把文字擦成白块，
     * 因此整行跳过，直接保留原图像素。</p>
     *
     * @param original   OCR 原文
     * @param translated 译文
     * @return true 表示不擦除、不绘制
     */
    private boolean isNoOp(String original, String translated) {
        return isNoOp(original, translated, null);
    }

    /**
     * 判断这一行是否「不需要回写」。
     *
     * <p>2026-11-28 修复：增加目标语言参数。原文含中文但目标不是中文时，
     * 「原文=译文」只可能是模型原样吐回中文的翻译失败，绝不是「无需翻译」。
     * 旧实现在这种情形判 no-op → 不擦不画 → 整段中文留在成图（森宝详情-2/15）。
     * 现在这类行强制走擦除流程，至少底图不留中文。</p>
     */
    private boolean isNoOp(String original, String translated, String target) {
        if (translated == null || translated.isBlank()) {
            // 中文原文 + 非中文目标：即使译文被清空也必须擦除，不能保留原像素
            if (target != null && !target.toLowerCase().startsWith("zh")
                    && containsCjk(original)) {
                return false;
            }
            return true;
        }
        if (original == null) {
            return false;
        }
        // 中文原文 + 非中文目标 + 译文仍是中文 = 翻译失败，强制擦除
        if (target != null && !target.toLowerCase().startsWith("zh")
                && containsCjk(original) && containsCjk(translated)) {
            return false;
        }
        String a = original.replaceAll("\\s+", "").toLowerCase();
        String b = translated.replaceAll("\\s+", "").toLowerCase();
        return !a.isEmpty() && a.equals(b);
    }

    /**
     * 行框是否与某个 noop 保护区高度重叠（以较小框面积计 &gt;50%）。
     *
     * <p>重叠到这个程度说明两行检出的是同一处物理文字：一次解读可翻译、一次解读
     * 原样返回（noop）。保留 noop 解读、丢弃可翻译解读，才能守住「原像素零损耗」
     * ——否则擦除减法会留下零擦除块，被门禁当成 100% 残留误报（详情-11 实测）。</p>
     */
    private static boolean overlapsProtected(Rectangle bounds, List<Rectangle> protectedBoxes) {
        if (bounds == null || protectedBoxes.isEmpty()) {
            return false;
        }
        long area = (long) bounds.width * bounds.height;
        if (area <= 0) {
            return false;
        }
        for (Rectangle pb : protectedBoxes) {
            Rectangle inter = bounds.intersection(pb);
            if (inter.isEmpty()) {
                continue;
            }
            long interArea = (long) inter.width * inter.height;
            long smaller = Math.min(area, (long) pb.width * pb.height);
            if (interArea * 2 > smaller) {
                return true;
            }
        }
        return false;
    }

    private boolean containsCjk(String s) {
        if (s == null) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) return true;
        }
        return false;
    }

    /**
     * 把 Tesseract 语言代码转换为界面可读的中文名称。
     *
     * <p>仅用于自动检测模式下向用户展示「检测到的是英文/中文」，
     * 与控制器中下拉框的标签保持一致。</p>
     *
     * @param code Tesseract 语言代码
     * @return 可读名称，未收录的代码原样返回
     */
    private String labelFor(String code) {
        return switch (code) {
            case "eng" -> "English（英文）";
            case "chi_sim" -> "中文简体";
            case "eng+chi_sim", "chi_sim+eng" -> "中英混合";
            default -> code;
        };
    }

    /**
     * 把上传文件解码为 {@link BufferedImage}，并在解码阶段就做尺寸归一化（P0-1）。
     *
     * <p>旧实现 {@code ImageIO.read(in)} 一次解出整图：入口不设尺寸上限时，
     * 10MB 的 JPEG 可以是 24MP 甚至更大，后续每份全图缓冲都按 4 字节/像素计。</p>
     *
     * <p>现在分三步控制：</p>
     * <ol>
     *   <li>先用 {@link ImageReader} 只读宽高（不解码像素），超过
     *       {@code max-total-pixels}（默认 40MP）直接返回 413；</li>
     *   <li>超限时通过 {@link ImageReadParam#setSourceSubsampling} 让 JPEG 解码器
     *       <b>跳过部分像素直接解出目标尺寸</b>，全尺寸像素根本不进堆；</li>
     *   <li>解码后若仍超限（如插件不支持降采样），再等比缩放一次兜底。</li>
     * </ol>
     *
     * @param file 上传的文件
     * @return 归一化后的图片
     * @throws ApiException 格式不支持、读取失败或像素超上限（413）时抛出
     */
    private BufferedImage readImage(MultipartFile file) {
        try (InputStream in = file.getInputStream()) {
            BufferedImage image = decodeNormalized(in);
            if (image == null) {
                throw new ApiException("无法识别该图片格式，请上传 PNG / JPG / BMP 图片");
            }
            return image;
        } catch (ApiException e) {
            throw e;
        } catch (IOException e) {
            throw new ApiException("读取图片失败: " + e.getMessage(), e);
        }
    }

    /** 用 ImageReader 解码并归一化：先读宽高判 413，再按需降采样解码。 */
    private BufferedImage decodeNormalized(InputStream in) throws IOException {
        // 注意：ImageInputStream 必须只包一层、 readers 也从同一个 stream 发现，
        // 否则第二个包装器会拿到已被预读耗尽的底层流（P0-1 实测踩坑）
        try (ImageInputStream stream = ImageIO.createImageInputStream(in)) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) {
                return null;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(stream);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if ((long) width * height > appProperties.getMaxTotalPixels()) {
                    throw new ApiException("图片像素超过上限（"
                            + appProperties.getMaxTotalPixels() / 1_000_000 + "MP），请压缩后重试", 413);
                }
                int step = subsampleStep(width, height);
                ImageReadParam param = reader.getDefaultReadParam();
                if (step > 1) {
                    try {
                        param.setSourceSubsampling(step, step, 0, 0);
                    } catch (IllegalArgumentException e) {
                        // 个别插件不支持降采样：保持 step=1，解码后由 normalize 兜底缩放
                        log.info("解码器不支持降采样，解码后整图缩放兜底：{}", reader.getFormatName());
                    }
                }
                BufferedImage decoded = reader.read(0, param);
                return normalize(decoded);
            } finally {
                reader.dispose();
            }
        }
    }

    /** 按长边与像素上限计算降采样步长（每 step 个像素取 1 个）。 */
    private int subsampleStep(int width, int height) {
        int step = 1;
        long maxSide = appProperties.getMaxInputSide();
        long maxPixels = appProperties.getMaxInputPixels();
        if (Math.max(width, height) > maxSide) {
            step = (int) Math.ceil((double) Math.max(width, height) / maxSide);
        }
        if ((long) (width / step) * (height / step) > maxPixels) {
            int byPixels = (int) Math.ceil(Math.sqrt((double) width * height / maxPixels));
            step = Math.max(step, byPixels);
        }
        return Math.max(1, step);
    }

    /**
     * 解码后兜底归一化：超出长边/像素上限时等比缩放到限内（双线性插值）。
     *
     * <p>降采样步长用向上取整计算，正常情况下解码结果已在限内，本方法直接返回原图；
     * 只有插件不支持降采样时才真正触发缩放。</p>
     */
    private BufferedImage normalize(BufferedImage image) {
        if (image == null) {
            return null;
        }
        int width = image.getWidth();
        int height = image.getHeight();
        double bySide = Math.min(1.0,
                (double) appProperties.getMaxInputSide() / Math.max(width, height));
        double byPixels = Math.min(1.0, Math.sqrt(
                (double) appProperties.getMaxInputPixels() / ((long) width * height)));
        double scale = Math.min(bySide, byPixels);
        if (scale >= 1.0) {
            return image;
        }
        int newWidth = Math.max(1, (int) Math.round(width * scale));
        int newHeight = Math.max(1, (int) Math.round(height * scale));
        log.info("输入图片归一化：{}x{} -> {}x{}（内存优化，控制全图缓冲上界）",
                width, height, newWidth, newHeight);
        BufferedImage out = new BufferedImage(newWidth, newHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.drawImage(image, 0, 0, newWidth, newHeight, null);
        } finally {
            g.dispose();
        }
        return out;
    }
}
