package com.example.demo.apikey;

import com.example.demo.config.ApiKeyProperties;
import com.example.demo.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 开放接口鉴权拦截器：保护 {@code /api/open/**} 下的所有第三方调用。
 *
 * <p>支持两种密钥传递方式：</p>
 * <ul>
 *   <li>请求头 {@code X-API-Key: ikt_xxx}（推荐）；</li>
 *   <li>标准鉴权头 {@code Authorization: Bearer ikt_xxx}（兼容 OAuth 习惯）。</li>
 * </ul>
 *
 * <p>校验顺序：开关 → 取密钥 → 哈希查表（无效/吊销 401）→ 权限范围
 * （403）→ 当日配额（429）。通过后把记录挂到请求属性
 * {@link #ATTR_KEY} 供控制器读取，并透传 OPTIONS 预检请求。</p>
 */
@Component
public class ApiKeyAuthInterceptor implements HandlerInterceptor {

    /** 请求属性键：鉴权通过后的 Key 记录。 */
    public static final String ATTR_KEY = "apiKeyRecord";

    /** 开放接口统一要求的权限范围。 */
    public static final String SCOPE_TRANSLATE = "translate";

    private final ApiKeyStore store;
    private final UsageService usageService;
    private final ApiKeyProperties properties;

    public ApiKeyAuthInterceptor(ApiKeyStore store, UsageService usageService,
                                 ApiKeyProperties properties) {
        this.store = store;
        this.usageService = usageService;
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                             Object handler) {
        // CORS 预检不携带自定义头，直接放行
        if (HttpMethod.OPTIONS.matches(request.getMethod())) {
            return true;
        }
        if (!properties.isEnabled()) {
            throw new ApiException("开放接口未启用（apikey.enabled=false）", 503);
        }

        String rawKey = extractKey(request);
        if (rawKey == null) {
            throw new ApiException("缺少 API Key：请在请求头 X-API-Key 或 "
                    + "Authorization: Bearer 中携带密钥", 401);
        }
        ApiKeyRecord record = store.findByRawKey(rawKey);
        if (record == null || !record.isActive()) {
            // 不区分「密钥不存在」与「已吊销」，避免给攻击者探测线索
            throw new ApiException("API Key 无效或已被吊销", 401);
        }
        if (!record.hasScope(SCOPE_TRANSLATE)) {
            throw new ApiException("该 Key 不具备 translate 调用权限，请联系管理员", 403);
        }
        usageService.checkQuota(record);

        request.setAttribute(ATTR_KEY, record);
        return true;
    }

    /**
     * 提取请求中的明文密钥。
     *
     * <p>注意：密钥只在这里短暂存在于字符串中，绝不写入任何日志。</p>
     */
    private String extractKey(HttpServletRequest request) {
        String header = request.getHeader("X-API-Key");
        if (header != null && !header.isBlank()) {
            return header.trim();
        }
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).trim();
        }
        return null;
    }
}
