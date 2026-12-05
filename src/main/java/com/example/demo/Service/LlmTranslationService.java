package com.example.demo.service;

import com.example.demo.config.TranslationProperties;
import com.example.demo.model.TranslationOutcome;
import com.example.demo.translate.TranslationPostProcessor;
import com.example.demo.translate.TranslationTextPreprocessor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调用云端 OpenAI 兼容 {@code /chat/completions} 接口的大模型翻译实现
 * （默认智谱 glm-4-flash，兼容任何遵循同一协议的云端服务）。
 *
 * <p><b>设计要点：</b>让模型直接返回一个 JSON 数组，而不是常见的「编号列表」自由文本。
 * 这样解析结果时只需读取数组下标，就能保证译文与原文严格一一对应，
 * 避免用正则去猜「1. xxx / 2. yyy」这类格式的歧义。</p>
 *
 * <p><b>准确性优化（本次）：</b></p>
 * <ol>
 *   <li>送入模型前用 {@link TranslationTextPreprocessor} 归一化 OCR 噪声；</li>
 *   <li>按「行数 + 总字符数」双预算分批，避免超长行顶爆单次请求；</li>
 *   <li>纯符号行 / 已是目标语言的行跳过模型，按原索引回填，不破坏条数契约；</li>
 *   <li>跨批携带术语一致性提示，同一张图里的固定搭配不会因为分批而译法漂移；</li>
 *   <li>解析后逐条 {@link TranslationPostProcessor} 清理与术语兜底；</li>
 *   <li>新增 {@link #translateCloudLenient}：单批失败只把该批置空，由上层逐条兜底，
 *       不再「一处失败、整图降级」。</li>
 * </ol>
 *
 * <p>原有 {@link #translateCloud} 的行为（失败即抛异常触发上层降级）保持不变。</p>
 */
@Service
public class LlmTranslationService {

    private static final Logger log = LoggerFactory.getLogger(LlmTranslationService.class);

    /** 单次请求最多携带的行数（保留原值，控制上下文宽度）。 */
    private static final int MAX_LINES_PER_REQUEST = 8;

    /** 单次请求最多携带的字符数：长文本行不再挤在同一次请求里被截断。 */
    private static final int MAX_CHARS_PER_REQUEST = 600;

    /** 跨批一致性提示最多携带的术语条数，防止提示词膨胀。 */
    private static final int MAX_CONSISTENCY_HINTS = 12;

    /** 翻译配置（接口地址、模型名、密钥、超时）。 */
    private final TranslationProperties properties;
    /** JSON 序列化工具，由 JacksonConfig 提供。 */
    private final ObjectMapper mapper;
    /** Java 11 引入的同步 HTTP 客户端；连接超时固定 5 秒，读取超时按配置。 */
    private final HttpClient httpClient;

    /**
     * 构造器注入配置与 JSON 工具，并初始化 HTTP 客户端。
     *
     * @param properties 翻译配置
     * @param mapper     Jackson ObjectMapper
     */
    public LlmTranslationService(TranslationProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder()
                // 建连超时单独设为 5 秒：即使服务未启动，也能快速失败并触发降级
                .connectTimeout(Duration.ofSeconds(5))
                .build();
        log.info("翻译配置绑定检查：cloudEnabled={}, cloudBaseUrl={}, cloudModel={}, cloudKey是否为空={}, timeout={}s",
                properties.isCloudEnabled(), properties.getCloudBaseUrl(), properties.getCloudModel(),
                properties.getCloudApiKey() == null || properties.getCloudApiKey().isBlank(),
                properties.getTimeoutSeconds());
    }

    /**
     * 通过云端 OpenAI 兼容引擎（如智谱 glm-4-flash）批量翻译。
     *
     * <p>任何批次失败都直接抛异常，由 {@code SmartTranslationService} 整体降级。
     * 保留该入口是为了兼容既有调用方与测试。</p>
     *
     * @param texts      原文行列表
     * @param sourceLang 源语言代码
     * @param targetLang 目标语言代码
     * @return 译文 + 引擎标识 {@code cloud-model}
     * @throws Exception 配置未填 Key、网络错误或返回不合规时抛出
     */
    public TranslationOutcome translateCloud(List<String> texts, String sourceLang, String targetLang) throws Exception {
        if (properties.getCloudApiKey() == null || properties.getCloudApiKey().isBlank()) {
            throw new IllegalStateException("未配置云端翻译密钥 translation.cloud-api-key");
        }
        return translateWith(texts, sourceLang, targetLang,
                properties.getCloudBaseUrl(), properties.getCloudApiKey(), properties.getCloudModel(), "cloud-model", false);
    }

    /**
     * 容忍单批失败的翻译入口：失败的批次在结果里留 {@code null}，
     * 其余批次正常返回，由上层逐条用词典兜底。
     *
     * <p>与 {@link #translateCloud} 的关键区别：这里不把「一批网络抖动」放大成
     * 「整张图全部降级为词典」，大部分译文得以保留，显著提升可用性。</p>
     *
     * <p>不会因为「无 Key」而静默成功：配置缺失属于确定性错误，仍然抛出，
     * 由上层走整体降级路径。</p>
     *
     * @param texts      原文行列表
     * @param sourceLang 源语言代码
     * @param targetLang 目标语言代码
     * @return 译文列表；失败批次对应位置为 null
     * @throws Exception 配置未填 Key 等确定性错误
     */
    public List<String> translateCloudLenient(List<String> texts, String sourceLang, String targetLang) throws Exception {
        if (properties.getCloudApiKey() == null || properties.getCloudApiKey().isBlank()) {
            throw new IllegalStateException("未配置云端翻译密钥 translation.cloud-api-key");
        }
        TranslationOutcome outcome = translateWith(texts, sourceLang, targetLang,
                properties.getCloudBaseUrl(), properties.getCloudApiKey(), properties.getCloudModel(), "cloud-model", true);
        return outcome.translations();
    }

    /**
     * 通用翻译调用：预处理 → 挑出需翻译的行 → 双预算分批 → 发送 → 按原索引回填。
     */
    private TranslationOutcome translateWith(List<String> texts, String sourceLang, String targetLang,
                                             String baseUrl, String apiKey, String model, String engine,
                                             boolean lenient) throws Exception {
        // 空输入无需请求模型，直接返回，避免不必要的网络开销
        if (texts == null || texts.isEmpty()) {
            return new TranslationOutcome(List.of(), engine);
        }

        // 1) 预处理：全角转半角、撇号统一、去零宽/控制字符、空白折叠
        List<String> cleaned = new ArrayList<>(texts.size());
        for (String text : texts) {
            cleaned.add(TranslationTextPreprocessor.clean(text));
        }

        // 2) 挑出真正需要翻译的行，并记录它们在原文列表中的下标
        List<Integer> translateIndexes = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        for (int i = 0; i < cleaned.size(); i++) {
            String text = cleaned.get(i);
            if (!text.isEmpty() && TranslationTextPreprocessor.isTranslatable(text)
                    && !TranslationTextPreprocessor.alreadyInTargetLanguage(text, targetLang)) {
                translateIndexes.add(i);
                pending.add(text);
            }
        }
        // 默认结果=清洗后的原文：跳过的行保持原样，索引天然对齐
        List<String> result = new ArrayList<>(cleaned);

        if (!pending.isEmpty()) {
            Map<String, String> hints = new LinkedHashMap<>();
            List<List<String>> batches = splitBatches(pending);
            int offset = 0;
            for (List<String> batch : batches) {
                List<String> translated = null;
                try {
                    translated = sendChunk(batch, sourceLang, targetLang, baseUrl, apiKey, model, hints);
                    // 已成功批次贡献术语提示，供后续批次保持译法一致
                    collectHints(batch, translated, targetLang, hints);
                } catch (Exception e) {
                    if (!lenient) {
                        throw e;
                    }
                    log.warn("云端翻译单批失败（{} 行），该批留空交由上层兜底：{}", batch.size(), e.getMessage());
                }
                for (int k = 0; k < batch.size(); k++) {
                    // lenient 模式下失败批次写 null；严格模式下抛异常前不会走到这里
                    result.set(translateIndexes.get(offset + k), translated == null ? null : translated.get(k));
                }
                offset += batch.size();
            }
            // C 类修复：空译文 / 未翻译行单行重试。模型对个别行偶发返回空串或原样吐回
            // （常见于固定搭配、全大写标题、撇号词），同一批里重试往往复现同样结果；
            // 单行请求没有「多行合并」问题，模型面对唯一一行时翻译成功率高得多。
            // lenient 模式下整批失败留下的 null 也会走到这里，成为比词典更细的一层兜底。
            List<Integer> retryTargets = new ArrayList<>();
            for (int k = 0; k < pending.size(); k++) {
                String value = result.get(translateIndexes.get(k));
                if (value == null || value.isBlank() || looksUntranslated(value, targetLang)) {
                    retryTargets.add(k);
                }
            }
            for (int k : retryTargets) {
                try {
                    String retried = sendChunk(List.of(pending.get(k)), sourceLang, targetLang,
                            baseUrl, apiKey, model, hints).get(0);
                    if (retried != null && !retried.isBlank() && !looksUntranslated(retried, targetLang)) {
                        result.set(translateIndexes.get(k), retried);
                        log.info("空/未翻译单行重试成功：{} -> {}", pending.get(k), retried);
                    }
                } catch (Exception e) {
                    log.warn("单行重试失败（{}），交由上层词典兜底：{}", pending.get(k), e.getMessage());
                }
            }
            log.info("模型翻译完成：{} 行（需翻译 {} 行 / {} 批，单行重试 {} 行），引擎={} ({})",
                    result.size(), pending.size(), batches.size(), retryTargets.size(), model, engine);
        } else {
            log.info("模型翻译跳过：{} 行均无需翻译（纯符号或已是目标语言），引擎={}", result.size(), engine);
        }
        return new TranslationOutcome(result, engine);
    }

    /**
     * 按「最多 8 行 + 最多 600 字符」双预算切批。
     *
     * <p>单行超过 600 字符时独占一批（不硬切字符串，避免把句子拦腰截断）；
     * 短行则尽量凑满上下文，让模型看到同一张图的更多相邻文案。</p>
     *
     * @param texts 待翻译文本（已预处理）
     * @return 分批列表，每批非空
     */
    static List<List<String>> splitBatches(List<String> texts) {
        List<List<String>> batches = new ArrayList<>();
        List<String> current = new ArrayList<>();
        int chars = 0;
        for (String text : texts) {
            int len = text == null ? 0 : text.length();
            if (!current.isEmpty()
                    && (current.size() >= MAX_LINES_PER_REQUEST || chars + len > MAX_CHARS_PER_REQUEST)) {
                batches.add(current);
                current = new ArrayList<>();
                chars = 0;
            }
            current.add(text);
            chars += len;
        }
        if (!current.isEmpty()) {
            batches.add(current);
        }
        return batches;
    }

    /**
     * 从已成功的批次里抽取「原文 → 实际译文」作为后续批次的术语提示。
     *
     * <p>只收录原文基本就是术语表中某条固定搭配（占比 ≥ 50%）、且译文确实翻出来了的行。
     * 术语表已覆盖图片场景的高频固定搭配，把这些译法显式带入后续批次，
     * 可避免「同一张图同一个词两种译法」。</p>
     */
    private void collectHints(List<String> sources, List<String> translations, String targetLang,
                              Map<String, String> hints) {
        if (hints.size() >= MAX_CONSISTENCY_HINTS) {
            return;
        }
        int count = Math.min(sources.size(), translations.size());
        for (int i = 0; i < count && hints.size() < MAX_CONSISTENCY_HINTS; i++) {
            String source = sources.get(i);
            String translation = translations.get(i);
            if (source == null || source.isBlank() || translation == null || translation.isBlank()) {
                continue;
            }
            String term = TranslationGlossary.match(source);
            // 未在术语表中的普通短句也参与一致性：只要该行几乎就是一条完整文案
            boolean dominant = term != null && term.length() >= source.length() * 0.5;
            if (!dominant || looksUntranslated(translation, targetLang)) {
                continue;
            }
            hints.putIfAbsent(source.trim(), translation.trim());
        }
    }

    /** 目标为中文时，译文拉丁字母占比 > 0.5 视为没翻出来，不纳入一致性提示。 */
    /**
     * 译文是否仍是「源语言」（即没翻译）。
     *
     * <p>2026-11-28 修复：原实现只检查「目标=中文时译文仍是英文」，目标=英文时直接
     * {@code return false}。中译英时模型偶尔原样吐回整段中文（森宝详情-2/详情-15 的
     * 长段落实测复现），单行重试与译文回检全部失效，中文原文被当成 no-op 留在成图。
     * 现在按目标语言双向判定：目标是中文就查拉丁字母占比，目标是英文/其他 languages
     * 就查 CJK 占比，任一侧超过 0.5 都判为未翻译，触发单行重试。</p>
     */
    private boolean looksUntranslated(String text, String targetLang) {
        boolean toChinese = targetLang != null && targetLang.toLowerCase().startsWith("zh");
        int latin = 0, cjk = 0, letters = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isLetter(c)) {
                continue;
            }
            letters++;
            if (c < 0x250) {
                latin++;
            } else if (c >= 0x4E00 && c <= 0x9FFF) {
                cjk++;
            }
        }
        if (letters == 0) {
            return false;
        }
        // 目标中文：拉丁字母占多数 = 没翻；目标英文/其他：CJK 占多数 = 没翻
        return toChinese ? (double) latin / letters > 0.5
                         : (double) cjk / letters > 0.5;
    }

    /**
     * 发出单批请求并解析译文数组；条数/格式不符先整批重试一次，仍失败则对半拆分递归翻译。
     */
    private List<String> sendChunk(List<String> texts, String sourceLang, String targetLang,
                                   String baseUrl, String apiKey, String model,
                                   Map<String, String> hints) throws Exception {
        // 拼接 URL，去掉 baseUrl 末尾可能存在的斜杠，避免出现 "//chat/completions"
        String url = trimTrailingSlash(baseUrl) + "/chat/completions";
        FormatException lastError = null;
        // 模型偶尔会把两行合并成一条返回（条数不符会导致译文错位），整批重试一次通常即可恢复
        for (int attempt = 1; attempt <= 2; attempt++) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            // 低温度让翻译更确定、可复现，减少模型自由发挥
            body.put("temperature", 0.2);
            body.put("messages", List.of(
                    Map.of("role", "system", "content", buildSystemPrompt(sourceLang, targetLang, hints)),
                    // 用户消息直接放原文数组的 JSON 字符串，模型照着这个数组逐条翻译
                    Map.of("role", "user", "content", mapper.writeValueAsString(texts))
            ));

            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    // 整体超时不低于 5 秒，防止模型卡住时请求永久挂起
                    .timeout(Duration.ofSeconds(Math.max(5, properties.getTimeoutSeconds())))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json");
            // 仅在配置了密钥时才加 Authorization 头：本地网关通常不需要鉴权
            if (apiKey != null && !apiKey.isBlank()) {
                builder.header("Authorization", "Bearer " + apiKey.trim());
            }
            // 显式指定 UTF-8，保证中文原文不会被平台默认编码（如 GBK）破坏
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(body), StandardCharsets.UTF_8)).build();

            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() / 100 != 2) {
                // 非 2xx 视为失败；截取响应体前 200 字符，避免日志过长
                // 网络/服务端错误不走重试与拆批，直接交给上层降级
                throw new IllegalStateException("模型接口返回 HTTP " + response.statusCode()
                        + ": " + abbreviate(response.body()));
            }

            // 按 OpenAI 响应结构逐层取值：choices[0].message.content
            JsonNode root = mapper.readTree(response.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            try {
                return parseArray(content, texts, targetLang);
            } catch (FormatException e) {
                lastError = e;
                log.warn("模型翻译第 {} 次尝试条数/格式不符（{}），{}", attempt, e.getMessage(),
                        attempt < 2 ? "自动重试" : "改用拆批逐条翻译");
            }
        }
        // 整批重试无效：说明模型对该输入稳定地合并行（如把两行短文本合成一条译文），
        // 再重试结果大概率相同。改为对半拆分成更小的子批递归翻译——
        // 单行请求不存在「合并」问题，能保证译文条数与原文严格对齐。
        if (texts.size() > 1) {
            int mid = texts.size() / 2;
            log.warn("条数不符拆批重译：{} 行拆分为 {} + {}", texts.size(), mid, texts.size() - mid);
            List<String> merged = new ArrayList<>(texts.size());
            merged.addAll(sendChunk(texts.subList(0, mid), sourceLang, targetLang, baseUrl, apiKey, model, hints));
            merged.addAll(sendChunk(texts.subList(mid, texts.size()), sourceLang, targetLang, baseUrl, apiKey, model, hints));
            return merged;
        }
        throw lastError;
    }

    /**
     * 把模型返回的文本内容解析为字符串数组，并严格校验数量。
     *
     * <p>模型输出并不总是干净的 JSON，常见「不守规矩」的情况有：</p>
     * <ul>
     *   <li>用 {@code ```json ... ```} 代码块包裹；</li>
     *   <li>在 JSON 前后加一句「好的，翻译如下：」之类的说明；</li>
     *   <li>返回一个对象，如 {@code {"translations": [...]}}，而不是裸数组。</li>
     * </ul>
     * <p>本方法逐一兜住这三种情况：剥离代码围栏 → 截取第一个 {@code [} 到最后一个 {@code ]}
     * 之间的内容 → 若解析结果是对象则取其中第一个数组字段。最后强制要求
     * 数组长度等于输入行数，否则抛 {@link FormatException} 触发重试/降级，避免译文错位。</p>
     *
     * <p>解析出的每条译文都会经过 {@link TranslationPostProcessor#finish} 清理格式噪声
     * 并做术语一致性兜底。</p>
     *
     * @param raw      模型返回的原始 content 文本
     * @param sources  本批原文（用于术语兜底）
     * @param target   目标语言代码
     * @return 解析并清理后的译文列表
     * @throws FormatException 格式非法或数量不符时抛出
     */
    List<String> parseArray(String raw, List<String> sources, String target) {
        String text = raw == null ? "" : raw.trim();
        // 情况 1：剥离 markdown 代码围栏
        if (text.startsWith("```")) {
            int firstLine = text.indexOf('\n');
            if (firstLine > 0) {
                text = text.substring(firstLine + 1);
            }
            int fence = text.lastIndexOf("```");
            if (fence >= 0) {
                text = text.substring(0, fence);
            }
            text = text.trim();
        }
        // 情况 2：截取最外层方括号内容，丢掉前后的解释文字
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        String json = (start >= 0 && end > start) ? text.substring(start, end + 1) : text;
        JsonNode node;
        try {
            node = mapper.readTree(json);
        } catch (Exception e) {
            throw new FormatException("模型返回不是合法 JSON：" + abbreviate(raw));
        }
        if (node == null || node.isNull()) {
            throw new FormatException("模型返回内容为空");
        }
        // 情况 3：结果是对象时，取其中第一个数组类型的字段
        JsonNode array = null;
        if (node.isArray()) {
            array = node;
        } else if (node.isObject()) {
            Iterator<JsonNode> fields = node.elements();
            while (fields.hasNext()) {
                JsonNode candidate = fields.next();
                if (candidate.isArray()) {
                    array = candidate;
                    break;
                }
            }
        }
        // 最终校验：必须拿到数组且条数与原文一致，否则译文会错位
        if (array == null || array.size() != sources.size()) {
            throw new FormatException("模型返回格式不符合要求：期望 " + sources.size()
                    + " 条，实际 " + (array == null ? 0 : array.size()) + " 条");
        }
        List<String> result = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            JsonNode item = array.get(i);
            // 非字符串元素（如数字）转成文本，保证列表里都是 String
            String translated = item.isTextual() ? item.asText() : item.toString();
            result.add(TranslationPostProcessor.finish(translated, sources.get(i), target));
        }
        return result;
    }

    /**
     * 构造 system 提示词。
     *
     * <p>用明确的自然语言规则约束输出格式（只输出 JSON 数组、数量与顺序不变、
     * 不要解释文字），并在末尾提醒模型这些是从图片里抠出的短文本，
     * 译文应简洁——这能显著减少模型「啰嗦」导致解析失败的概率。</p>
     *
     * @param source 源语言代码
     * @param target 目标语言代码
     * @param hints  同一张图先前批次已确立的译法（可为空）
     * @return 英文 system prompt（多数模型对英文指令遵循更稳定）
     */
    private String buildSystemPrompt(String source, String target, Map<String, String> hints) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("You are a professional translator embedded in an image translation website. ")
                .append("Translate the given JSON array of strings from ").append(languageName(source))
                .append(" to ").append(languageName(target)).append(". ")
                .append("Rules: (1) output ONLY a valid JSON array of strings; ")
                .append("(2) keep EXACTLY the same number of items and the same order as the input; ")
                .append("(3) no explanations, no markdown, no extra keys; ")
                // 整句语义 + 画面上下文（P0-03）
                .append("(4) all items belong to the SAME image — translate each item as a complete semantic unit, ")
                .append("never word by word or line by line, and use the whole array as context; ")
                // 语气一致性（P0-03 中「语义相反」问题的约束）
                .append("(5) preserve the original tone — playful marketing copy must stay playful, ")
                .append("and the translation must never invert or contradict the original meaning. ")
                // 地道度：避免「为玩笑而工作」这类逐词直译
                .append("(6) write like native e-commerce copy in ").append(languageName(target))
                .append(", not a word-for-word rendering: ")
                .append("keep jokes and puns working in the target language, drop English articles/prepositions ")
                .append("instead of translating them literally, and never produce stiff literal phrases ")
                .append("such as 'makes them work for the joke' word-by-word. ")
                /*
                 * 词间空格（详情-1 翻译图出现 "Hand TowelPlush Toy" 黏连）：
                 * 相邻的「小写字母 + 大写字母」是英文单词被拼在一起的典型信号，
                 * 明确要求模型保留词间空格，避免绘制到图上后无法自动断词。
                 */
                .append("(7) when the target uses the Latin alphabet, keep a single normal space ")
                .append("between adjacent words — never concatenate words ")
                .append("(e.g. write 'Towel Plush', NOT 'TowelPlush'); ")
                // 新增：数字/专名保留、禁止给译文加引号或前缀、无语义项原样返回
                .append("(8) keep digits, dates, URLs, emails, brand names and all-caps abbreviations unchanged; ")
                .append("(9) never wrap a translation in quotes or markdown, never add prefixes like ")
                .append("'Translation:' or '译文：'; ")
                .append("(10) if an item has no linguistic content (e.g. '123' or '---'), return it unchanged. ")
                .append("(11) map Chinese brackets 【】 to English parentheses () and 「」 to double quotes; ")
                .append("never emit curly braces {} or single-quoted phrases. ")
                .append("The strings are short texts extracted from an image, so keep translations concise.");
        if (!isChinese(target)) {
            prompt.append(" (12) The target language does not use Chinese characters: never keep any ")
                  .append("Chinese character in the output; for Chinese aircraft designations use ")
                  .append("H-20 / Y-20 / J-20 / Z-20, and keep model numbers unchanged.");
        }
        // 目标语言为中文时追加固定搭配/玩法名称译法表
        if (isChinese(target)) {
            prompt.append(TranslationGlossary.promptSection());
        }
        // 跨批一致性提示：同一张图先前的译法必须沿用
        if (hints != null && !hints.isEmpty()) {
            prompt.append(" (11) Keep terminology consistent across the whole image; ")
                  .append("reuse these already-established renderings verbatim where they apply:\n");
            for (Map.Entry<String, String> hint : hints.entrySet()) {
                prompt.append("   - \"").append(hint.getKey()).append("\" => \"")
                      .append(hint.getValue()).append("\"\n");
            }
        }
        return prompt.toString();
    }

    /** 目标语言是否为中文（决定是否下发中文术语表）。 */
    private boolean isChinese(String code) {
        if (code == null) {
            return false;
        }
        String lower = code.toLowerCase();
        return lower.startsWith("zh") || lower.equals("chi_sim");
    }

    /**
     * 把语言代码转成提示词中使用的自然语言名称。
     *
     * <p>直接把 {@code zh-CN} 这类代码塞进提示词，模型未必能准确理解；
     * 转换成 {@code Simplified Chinese} 效果更稳定。</p>
     *
     * @param code 语言代码
     * @return 语言英文名称；未收录的代码原样返回
     */
    private String languageName(String code) {
        if (code == null) return "English";
        return switch (code.toLowerCase()) {
            case "zh-cn", "zh", "chi_sim" -> "Simplified Chinese";
            case "zh-tw" -> "Traditional Chinese";
            case "en" -> "English";
            case "ja" -> "Japanese";
            case "ko" -> "Korean";
            case "fr" -> "French";
            case "de" -> "German";
            case "es" -> "Spanish";
            case "ru" -> "Russian";
            case "auto" -> "the automatically detected source language";
            case "eng+chi_sim", "chi_sim+eng" -> "English and Simplified Chinese";
            default -> code;
        };
    }

    /**
     * @return 去掉末尾斜杠的 baseUrl，避免拼接出双斜杠
     */
    private String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    /**
     * 截断过长的文本，用于错误日志，避免把整个模型响应打进日志。
     *
     * @param text 原始文本
     * @return 最多 200 字符的摘要
     */
    private String abbreviate(String text) {
        if (text == null) return "";
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }

    /** 仅用于「模型返回格式/条数不符」的内部信号，区别于网络错误与 HTTP 错误。 */
    private static class FormatException extends IllegalStateException {
        FormatException(String message) {
            super(message);
        }
    }
}
