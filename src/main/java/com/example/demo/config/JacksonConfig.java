package com.example.demo.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Jackson JSON 工具的配置类。
 *
 * <p><b>为什么需要这个类：</b>本项目使用 Spring Boot 4，它的
 * {@code spring-boot-starter-webmvc} 起步依赖不再像旧版本那样传递引入
 * Jackson 的自动配置模块。虽然我们在 pom.xml 中显式添加了
 * {@code jackson-databind} 依赖，但 Spring 容器里不会自动生成
 * {@link ObjectMapper} 这个 Bean，导致注入它的服务（如
 * {@code LlmTranslationService}）启动失败并报
 * "No qualifying bean of type 'ObjectMapper' available"。</p>
 *
 * <p>因此这里通过 {@code @Bean} 方法手动创建并注册一个全局唯一的
 * ObjectMapper 实例，供所有需要 JSON 序列化/反序列化的组件共享。</p>
 */
@Configuration
public class JacksonConfig {

    /**
     * 注册一个 {@link ObjectMapper} Bean。
     *
     * <p>默认构造的 ObjectMapper 已能满足本项目的需求：</p>
     * <ul>
     *   <li>把翻译请求体（Map）序列化为 JSON 字符串；</li>
     *   <li>把模型返回的 JSON 文本解析为 {@code JsonNode} 树，再提取译文数组。</li>
     * </ul>
     *
     * @return 可供 Spring 容器注入的 ObjectMapper 单例
     */
    @Bean
    public ObjectMapper objectMapper() {
        return new ObjectMapper();
    }
}
