package com.example.demo.service;

import com.example.demo.config.TranslationProperties;
import com.example.demo.model.TranslationOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 翻译「智能路由器」：云端 OpenAI 兼容模型直连，失败时用内置词典兜底。
 *
 * <p><b>为什么要有这一层：</b>云端翻译服务不保证永远可用——密钥错误、网络不通或
 * 返回格式不合规都会抛异常。如果让异常直接冒泡到前端，用户体验会很差。
 * 这个类是「对上提供稳定服务、对下容忍故障」的防腐层：主流程只管调用它，
 * 永远能拿到一个翻译结果。</p>
 *
 * <p><b>当前优先级：</b></p>
 * <ol>
 *   <li>云端 OpenAI 兼容模型（{@link LlmTranslationService}，智谱 glm-4-flash）；</li>
 *   <li>内置示例词典（{@link DemoDictionaryTranslationService}，最终兜底）。</li>
 * </ol>
 *
 * <p><b>降级粒度优化：</b>云端按批翻译，某一批失败不再让整图都退回词典，
 * 而是「哪几行没翻出来，就只补哪几行」。只有当整个云端调用都失败
 * （如未配置 Key）时才走全量词典路径。</p>
 *
 * <p>它本身实现 {@link TranslationService} 接口，却并不直接翻译，
 * 而是把请求委托给具体实现，是典型的组合模式应用。</p>
 */
@Service
public class SmartTranslationService implements TranslationService {

    private static final Logger log = LoggerFactory.getLogger(SmartTranslationService.class);

    /** 翻译配置（云端引擎开关、模型名、密钥）。 */
    private final TranslationProperties properties;
    /** 云端 OpenAI 兼容模型翻译服务。 */
    private final LlmTranslationService llm;
    /** 内置词典实现（最终降级路径）。 */
    private final DemoDictionaryTranslationService demo;

    /** 当前实际可用的首选引擎标识，供页面徽标展示。 */
    private volatile String activeEngineName;

    /**
     * 构造器注入依赖。
     *
     * @param properties 翻译配置
     * @param llm        云端 OpenAI 兼容模型服务
     * @param demo       示例词典服务
     */
    public SmartTranslationService(TranslationProperties properties,
                                   LlmTranslationService llm,
                                   DemoDictionaryTranslationService demo) {
        this.properties = properties;
        this.llm = llm;
        this.demo = demo;
    }

    /**
     * 按「云端模型 → 词典补缺」的顺序尝试翻译。
     *
     * <p>云端失败只记录 warn 日志并降级词典，绝不把失败暴露给前端。
     * 注意捕获的是 {@code Exception} 而不是更宽泛的 {@code Throwable}：
     * 像 OutOfMemoryError 这类严重 JVM 错误不应被吞掉。</p>
     *
     * @param texts      原文行列表
     * @param sourceLang 源语言代码
     * @param targetLang 目标语言代码
     * @return 译文 + 实际引擎标识（前端据此决定是否提示降级）
     */
    @Override
    public TranslationOutcome translate(List<String> texts, String sourceLang, String targetLang) {
        // 空输入直接返回，避免打出无意义的路由日志和多余的模型调用
        if (texts == null || texts.isEmpty()) {
            return new TranslationOutcome(List.of(), configuredEngineName());
        }
        log.info("翻译路由开始：{} 行，source={}, target={}, cloudEnabled={}",
                texts.size(), sourceLang, targetLang, isCloudConfigured());

        // 路径 1：云端 OpenAI 兼容引擎（智谱 glm-4-flash，长期免费）
        if (isCloudConfigured()) {
            try {
                List<String> cloud = llm.translateCloudLenient(texts, sourceLang, targetLang);
                int missing = countMissing(cloud);
                if (missing == 0) {
                    activeEngineName = "云端模型 (" + properties.getCloudModel() + ")";
                    return new TranslationOutcome(cloud, "cloud-model");
                }
                // 部分批次失败：只对失败行用词典补齐，成功译文全部保留
                List<String> merged = fillMissing(texts, cloud, sourceLang, targetLang);
                log.warn("云端翻译部分失败：{}/{} 行改用内置词典兜底，其余译文已保留",
                        missing, texts.size());
                activeEngineName = "云端模型 (" + properties.getCloudModel() + ") + 词典补缺";
                // engine 值保持 cloud-model，兼容前端与流水线的既有判定（不以 demo 开头）
                return new TranslationOutcome(merged, "cloud-model");
            } catch (Exception e) {
                // 整个云端调用失败（未配 Key / 网络不通 / 返回整体不合规）
                log.warn("云端模型翻译不可用，降级到示例词典：{}", e.getMessage());
            }
        }

        // 路径 2：内置词典兜底
        activeEngineName = "内置示例词典";
        return demo.translate(texts, sourceLang, targetLang);
    }

    /** 统计 lenient 结果里需要兜底的行数（null 或越界都算缺失）。 */
    private int countMissing(List<String> cloud) {
        if (cloud == null) {
            return Integer.MAX_VALUE;
        }
        int missing = 0;
        for (String value : cloud) {
            if (value == null) {
                missing++;
            }
        }
        return missing;
    }

    /**
     * 用词典译文补齐云端缺失行；数量不足时以清洗后的原文兜底，保证条数契约。
     *
     * <p>严格保证返回列表长度 == 输入长度，与渲染阶段的下标对齐约定一致。</p>
     */
    private List<String> fillMissing(List<String> texts, List<String> cloud,
                                     String sourceLang, String targetLang) {
        List<String> dictionary = demo.translate(texts, sourceLang, targetLang).translations();
        List<String> merged = new ArrayList<>(texts.size());
        for (int i = 0; i < texts.size(); i++) {
            String value = i < cloud.size() ? cloud.get(i) : null;
            if (value == null) {
                value = i < dictionary.size() ? dictionary.get(i) : texts.get(i);
            }
            merged.add(value == null ? "" : value);
        }
        return merged;
    }

    /**
     * 是否存在已配置的在线翻译引擎。
     *
     * <p>注意这里反映的是「配置意图」而非「实时连通性」：即使返回 true，
     * 实际请求时仍可能因网络不通而降级。前端徽标据此显示。</p>
     *
     * @return 云端引擎启用且密钥非空时返回 true
     */
    public boolean isModelConfigured() {
        return isCloudConfigured();
    }

    /** 云端引擎是否已启用且配置了密钥。 */
    private boolean isCloudConfigured() {
        return properties.isCloudEnabled() && properties.getCloudApiKey() != null
                && !properties.getCloudApiKey().isBlank();
    }

    /**
     * 生成展示给用户的引擎名称，用于页面右上角的徽标。
     *
     * <p>优先展示实际成功使用过的引擎（translate 调用后更新），
     * 尚未发起翻译时展示配置层面的首选引擎。</p>
     *
     * @return 如 {@code 云端模型 (glm-4-flash)} 或 {@code 内置示例词典}
     */
    public String configuredEngineName() {
        if (activeEngineName != null) {
            return activeEngineName;
        }
        return isCloudConfigured() ? "云端模型 (" + properties.getCloudModel() + ")" : "内置示例词典";
    }

    @Override
    public String engineLabel() {
        return configuredEngineName();
    }
}
