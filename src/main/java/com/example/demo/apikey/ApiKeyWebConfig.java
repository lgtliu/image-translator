package com.example.demo.apikey;

import com.example.demo.config.ApiKeyProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Web 配置：把 {@link ApiKeyAuthInterceptor} 挂到 {@code /api/open/**} 路径上。
 *
 * <p>站点内页面与 {@code /api/translate} 等内部接口不受影响，
 * 只有前缀为 {@code /api/open} 的第三方开放接口需要 API Key 鉴权。</p>
 */
@Configuration
public class ApiKeyWebConfig implements WebMvcConfigurer {

    private final ApiKeyAuthInterceptor authInterceptor;

    public ApiKeyWebConfig(ApiKeyAuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/api/open/**");
    }
}
