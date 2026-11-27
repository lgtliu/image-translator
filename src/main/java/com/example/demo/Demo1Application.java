package com.example.demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 图片翻译网站的 Spring Boot 启动入口。
 *
 * <p>{@link SpringBootApplication} 是一个组合注解，它同时开启了三件事：</p>
 * <ol>
 *   <li>{@code @SpringBootConfiguration}：把本类声明为应用配置类；</li>
 *   <li>{@code @EnableAutoConfiguration}：根据 classpath 中存在的依赖自动装配 Bean
 *       （例如检测到 spring-webmvc 就自动启动内嵌 Tomcat）；</li>
 *   <li>{@code @ComponentScan}：以本类所在的 {@code com.example.demo} 包为根，
 *       递归扫描子包下的 {@code @Controller / @Service / @Component} 等组件。</li>
 * </ol>
 *
 * <p><b>注意包结构：</b>所有业务代码（config、controller、service、model、exception）
 * 都放在 {@code com.example.demo} 的子包下，正是为了让组件扫描能够覆盖到它们。
 * 这也是之前修复的问题之一——早期脚手架使用了大写包名（Controller/Service），
 * 而源码声明的是小写包名，在 Windows 上不敏感但打成 jar 后路径大小写敏感，
 * 导致 Spring 找不到类，应用启动失败。</p>
 */
@SpringBootApplication
public class Demo1Application {

    /**
     * 应用主入口。
     *
     * @param args 命令行参数。可用于临时覆盖配置，例如
     *             {@code --server.port=8091} 或 {@code --translation.model=glm-4-flash}，
     *             优先级高于 application.properties。
     */
    public static void main(String[] args) {
        SpringApplication.run(Demo1Application.class, args);
    }
}
