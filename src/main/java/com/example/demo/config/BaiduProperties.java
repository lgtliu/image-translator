package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 百度服务的配置，对应 application.properties 中 {@code translation.baidu.*}。
 *
 * <p>百度文本翻译已下线，当前仅百度通用 OCR（{@code BaiduOcrService}）
 * 通过 {@code BaiduTokenService} 使用 apiKey/secretKey 换取 access_token：
 * token 有效期 30 天，在内存中缓存，避免每次识别都重新换取。</p>
 */
@Component
@ConfigurationProperties(prefix = "translation.baidu")
public class BaiduProperties {

    /** 百度智能云应用的 API Key（client_id）。 */
    private String apiKey = "";

    /** 百度智能云应用的 Secret Key（client_secret）。 */
    private String secretKey = "";

    /** 获取 access_token 的地址，一般无需修改。 */
    private String tokenUrl = "https://aip.baidubce.com/oauth/2.0/token";

    /** 单次请求超时秒数。 */
    private int timeoutSeconds = 15;

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public String getSecretKey() {
        return secretKey;
    }

    public void setSecretKey(String secretKey) {
        this.secretKey = secretKey;
    }

    public String getTokenUrl() {
        return tokenUrl;
    }

    public void setTokenUrl(String tokenUrl) {
        this.tokenUrl = tokenUrl;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }
}
