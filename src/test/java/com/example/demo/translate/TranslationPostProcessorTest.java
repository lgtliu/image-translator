package com.example.demo.translate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 译文后处理器测试：覆盖 markdown/前缀/引号清理与术语一致性兜底。
 */
class TranslationPostProcessorTest {

    @Test
    @DisplayName("clean：去掉 markdown 加粗、反引号与代码围栏")
    void cleanMarkdown() {
        assertEquals("欢迎", TranslationPostProcessor.clean("**欢迎**"));
        assertEquals("hello", TranslationPostProcessor.clean("`hello`"));
        assertEquals("你好", TranslationPostProcessor.clean("```\n你好\n```"));
        assertEquals("sale", TranslationPostProcessor.clean("__sale__"));
    }

    @Test
    @DisplayName("clean：去掉模型自加的前缀与外层引号")
    void cleanPrefixAndQuotes() {
        assertEquals("你好", TranslationPostProcessor.clean("Translation: 你好"));
        assertEquals("世界", TranslationPostProcessor.clean("译文： 世界"));
        assertEquals("你好", TranslationPostProcessor.clean("\"你好\""));
        assertEquals("欢迎", TranslationPostProcessor.clean("“欢迎”"));
    }

    @Test
    @DisplayName("clean：空白折叠与 null 安全")
    void cleanWhitespaceAndNull() {
        assertEquals("你好 世界", TranslationPostProcessor.clean("  你好   \t 世界 "));
        assertEquals("", TranslationPostProcessor.clean(null));
        assertEquals("", TranslationPostProcessor.clean(""));
    }

    @Test
    @DisplayName("finish：术语未用推荐译法时强制兜底，用了则保留模型措辞")
    void finishGlossary() {
        // 旧错误译法「白象交换」被纠正
        assertEquals("白象礼物交换", TranslationPostProcessor.finish("白象交换", "White Elephant", "zh-CN"));
        // 已符合术语则保留
        assertEquals("白象礼物交换", TranslationPostProcessor.finish("白象礼物交换", "White Elephant", "zh-CN"));
        // 非中文目标不做术语兜底
        assertEquals("白象交换", TranslationPostProcessor.finish("白象交换", "White Elephant", "en"));
    }

    @Test
    @DisplayName("finish：术语只是长句片段时不强制，避免误伤整段译文")
    void finishSkipsTermFragmentInLongSource() {
        String source = "White Elephant Gift Swap Extravaganza";
        assertEquals("白象礼物大交换狂欢",
                TranslationPostProcessor.finish("白象礼物大交换狂欢", source, "zh-CN"));
    }

    @Test
    @DisplayName("finish：无术语命中的普通文本只做格式清理")
    void finishPlainText() {
        assertEquals("只笑一次", TranslationPostProcessor.finish("Translation: 只笑一次", "Have fun", "zh-CN"));
    }
}
