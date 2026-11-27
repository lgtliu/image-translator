package com.example.demo.service;

import com.example.demo.config.TranslationProperties;
import com.example.demo.model.TranslationOutcome;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 智能路由测试：覆盖全量成功、部分失败逐条兜底、整体降级与空输入。
 */
class SmartTranslationServiceTest {

    /** 用可控返回值的桩替代真实 LLM，避免测试依赖网络。 */
    private static class FakeLlm extends LlmTranslationService {
        private final List<String> result;
        private RuntimeException failure;

        FakeLlm(TranslationProperties properties, List<String> result) {
            super(properties, new ObjectMapper());
            this.result = result;
        }

        void failWith(RuntimeException e) {
            this.failure = e;
        }

        @Override
        public List<String> translateCloudLenient(List<String> texts, String sourceLang, String targetLang) {
            if (failure != null) {
                throw failure;
            }
            return result;
        }
    }

    private static TranslationProperties configuredProperties() {
        TranslationProperties properties = new TranslationProperties();
        properties.setCloudEnabled(true);
        properties.setCloudApiKey("test-key");
        properties.setCloudModel("glm-4-flash");
        return properties;
    }

    @Test
    @DisplayName("全量成功：直接返回云端译文，引擎标识为 cloud-model")
    void allSuccess() {
        TranslationProperties properties = configuredProperties();
        SmartTranslationService router = new SmartTranslationService(properties,
                new FakeLlm(properties, List.of("你好", "世界")), new DemoDictionaryTranslationService());

        TranslationOutcome outcome = router.translate(List.of("Hello", "World"), "eng", "zh-CN");

        assertEquals(List.of("你好", "世界"), outcome.translations());
        assertEquals("cloud-model", outcome.engine());
        assertTrue(router.configuredEngineName().contains("glm-4-flash"));
    }

    @Test
    @DisplayName("部分失败：只补缺失行，成功译文与条数契约均保留")
    void partialFallback() {
        TranslationProperties properties = configuredProperties();
        // 第 2 行云端失败；词典能把 EXIT 译成「出口」
        FakeLlm llm = new FakeLlm(properties, java.util.Arrays.asList("你好", null, "世界"));
        SmartTranslationService router = new SmartTranslationService(properties,
                llm, new DemoDictionaryTranslationService());

        TranslationOutcome outcome = router.translate(List.of("Hello", "EXIT", "World"), "eng", "zh-CN");

        assertEquals(List.of("你好", "出口", "世界"), outcome.translations());
        assertEquals("cloud-model", outcome.engine());
        assertTrue(router.configuredEngineName().contains("词典补缺"), router.configuredEngineName());
    }

    @Test
    @DisplayName("整体失败：降级词典，engine 与徽标切换为 demo-dictionary")
    void totalFallback() {
        TranslationProperties properties = configuredProperties();
        FakeLlm llm = new FakeLlm(properties, List.of());
        llm.failWith(new IllegalStateException("network down"));
        SmartTranslationService router = new SmartTranslationService(properties,
                llm, new DemoDictionaryTranslationService());

        TranslationOutcome outcome = router.translate(List.of("EXIT", "WELCOME"), "eng", "zh-CN");

        assertEquals(List.of("出口", "欢迎"), outcome.translations());
        assertEquals("demo-dictionary", outcome.engine());
        assertTrue(router.configuredEngineName().contains("内置示例词典"));
    }

    @Test
    @DisplayName("未配置密钥：不请求模型，直接走词典兜底")
    void noKeyUsesDictionary() {
        TranslationProperties properties = configuredProperties();
        properties.setCloudApiKey("  ");
        SmartTranslationService router = new SmartTranslationService(properties,
                new FakeLlm(properties, List.of("不应被使用")), new DemoDictionaryTranslationService());

        TranslationOutcome outcome = router.translate(List.of("EXIT"), "eng", "zh-CN");

        assertEquals(List.of("出口"), outcome.translations());
        assertEquals("demo-dictionary", outcome.engine());
    }

    @Test
    @DisplayName("空输入：不产生译文，且返回引擎名可读")
    void emptyInput() {
        TranslationProperties properties = configuredProperties();
        SmartTranslationService router = new SmartTranslationService(properties,
                new FakeLlm(properties, List.of()), new DemoDictionaryTranslationService());

        TranslationOutcome outcome = router.translate(List.of(), "eng", "zh-CN");

        assertTrue(outcome.translations().isEmpty());
        assertTrue(!router.configuredEngineName().isEmpty());
    }
}
