package com.example.demo.service;

import com.example.demo.config.BaiduProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/**
 * 百度 access_token 共享服务。
 *
 * <p>翻译和 OCR 两个引擎使用同一套 apiKey/secretKey，因此 token 必须共享，
 * 否则两个服务各自缓存一份会重复换取。token 有效期 30 天，这里提前 1 天刷新。</p>
 */
@Service
public class BaiduTokenService {

    private static final Logger log = LoggerFactory.getLogger(BaiduTokenService.class);

    private final BaiduProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    private volatile String cachedToken;
    private volatile Instant tokenExpireAt = Instant.EPOCH;

    public BaiduTokenService(BaiduProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * 获取有效的 access_token（带缓存）。
     *
     * <p>synchronized 保证并发下只有一个线程去换取，避免重复请求。</p>
     *
     * @return access_token
     * @throws Exception 鉴权失败时抛出
     */
    public synchronized String getAccessToken() throws Exception {
        if (cachedToken != null && Instant.now().isBefore(tokenExpireAt)) {
            return cachedToken;
        }
        if (properties.getApiKey() == null || properties.getApiKey().isBlank()
                || properties.getSecretKey() == null || properties.getSecretKey().isBlank()) {
            throw new IllegalStateException("百度 apiKey/secretKey 未配置");
        }

        String url = trimTrailingSlash(properties.getTokenUrl())
                + "?grant_type=client_credentials"
                + "&client_id=" + URLEncoder.encode(properties.getApiKey(), StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(properties.getSecretKey(), StandardCharsets.UTF_8);
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(Math.max(5, properties.getTimeoutSeconds())))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        HttpResponse<String> response = httpClient.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("百度鉴权接口 HTTP " + response.statusCode());
        }

        JsonNode root = mapper.readTree(response.body());
        String error = root.path("error").asText("");
        if (!error.isBlank()) {
            throw new IllegalStateException("百度鉴权失败：" + error + " "
                    + root.path("error_description").asText(""));
        }
        String token = root.path("access_token").asText("");
        if (token.isBlank()) {
            throw new IllegalStateException("百度鉴权响应中没有 access_token");
        }
        long expiresIn = root.path("expires_in").asLong(2592000);
        this.tokenExpireAt = Instant.now().plusSeconds(Math.max(60, expiresIn - 86400));
        this.cachedToken = token;
        log.info("已获取百度 access_token，有效期 {} 秒", expiresIn);
        return token;
    }

    private String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
