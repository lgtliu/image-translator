package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 翻译服务配置，对应 application.properties 中前缀为 {@code translation} 的属性。
 *
 * <p>这一层配置的设计目标是「翻译引擎可插拔」：业务代码只依赖
 * {@code TranslationService} 接口，具体走云端模型还是内置词典由这些属性决定，
 * 换引擎时无需改动任何 Java 代码，只需改配置。</p>
 *
 * <p>字段按「松散绑定」规则映射，例如 {@code translation.cloud-api-key} 对应
 * {@link #cloudApiKey}，{@code translation.timeout-seconds} 对应 {@link #timeoutSeconds}。</p>
 */
@Component
@ConfigurationProperties(prefix = "translation")
public class TranslationProperties {

    /**
     * 单次翻译请求的超时时间（秒）。
     *
     * <p>设置超时很重要：若云端服务不通或推理卡住，没有超时会导致 HTTP 请求一直挂起，
     * 前端页面将无法收到响应。超时后 {@code SmartTranslationService} 会捕获异常并降级。</p>
     */
    private int timeoutSeconds = 45;

    /**
     * 云端 OpenAI 兼容引擎的开关。
     *
     * <p>默认开启，指向智谱 glm-4-flash（长期免费）；
     * 关闭后直接使用内置示例词典，适合离线演示。</p>
     */
    private boolean cloudEnabled = true;

    /** 云端引擎的 OpenAI 兼容基础地址，默认智谱大模型开放平台。 */
    private String cloudBaseUrl = "https://open.bigmodel.cn/api/paas/v4";

    /** 云端引擎的 API 密钥（智谱开放平台获取，格式形如 id.secret）。 */
    private String cloudApiKey = "";

    /** 云端引擎使用的模型名，默认 glm-4-flash（智谱长期免费模型）。 */
    private String cloudModel = "glm-4-flash";

    /**
     * 语义单元开关（方案阶段3，translate.units）：开启后
     * 逐块判定语言（同语言跳过）、按长度预算构造 TranslationUnit 并做译文回检。
     */
    private boolean units = false;

    public boolean isCloudEnabled() {
        return cloudEnabled;
    }

    public void setCloudEnabled(boolean cloudEnabled) {
        this.cloudEnabled = cloudEnabled;
    }

    public String getCloudBaseUrl() {
        return cloudBaseUrl;
    }

    public void setCloudBaseUrl(String cloudBaseUrl) {
        this.cloudBaseUrl = cloudBaseUrl;
    }

    public String getCloudApiKey() {
        return cloudApiKey;
    }

    public void setCloudApiKey(String cloudApiKey) {
        this.cloudApiKey = cloudApiKey;
    }

    public String getCloudModel() {
        return cloudModel;
    }

    public void setCloudModel(String cloudModel) {
        this.cloudModel = cloudModel;
    }

    public boolean isUnits() {
        return units;
    }

    public void setUnits(boolean units) {
        this.units = units;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }
}
