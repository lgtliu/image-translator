package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 百度通用文字识别（OCR）配置，对应 {@code translation.baidu.ocr.*}。
 *
 * <p>复用百度翻译的 apiKey/secretKey 换取 access_token，
 * 调用 {@code /rest/2.0/ocr/v1/general_basic} 接口。
 * 该接口在账号中已开通权限，原生支持中英文，识别准确率高于内置 Tess4J 英文模型。</p>
 */
@Component
@ConfigurationProperties(prefix = "translation.baidu.ocr")
public class BaiduOcrProperties {

    /** 是否启用百度 OCR。 */
    private boolean enabled = true;

    /** OCR 接口地址。 */
    private String ocrUrl = "https://aip.baidubce.com/rest/2.0/ocr/v1/general_basic";

    /**
     * 识别语言类型：
     * CHN_ENG（中英文混合，默认）、ENG（纯英文）、CHN（纯中文）。
     */
    private String languageType = "CHN_ENG";

    /** 单次请求超时秒数。 */
    private int timeoutSeconds = 20;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getOcrUrl() {
        return ocrUrl;
    }

    public void setOcrUrl(String ocrUrl) {
        this.ocrUrl = ocrUrl;
    }

    public String getLanguageType() {
        return languageType;
    }

    public void setLanguageType(String languageType) {
        this.languageType = languageType;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }
}
