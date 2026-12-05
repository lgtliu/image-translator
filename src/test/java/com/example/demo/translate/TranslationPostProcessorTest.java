package com.example.demo.translate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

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
        // 非中文目标不做术语兜底；残留中文按 P0-4 清理为空，由上层判为失败译文
        assertEquals("", TranslationPostProcessor.finish("白象交换", "White Elephant", "en"));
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

    @Test
    @DisplayName("P0-4：非中文目标清除译文中的 CJK 残留")
    void finishStripsCjkResidueForNonChineseTarget() {
        assertEquals("H-20 - Strategic Bomber",
                TranslationPostProcessor.finish("H轰20-Strategic Bomber", "轰20-战略轰炸机", "en"));
        assertEquals("Key Linked Open/Close Technology",
                TranslationPostProcessor.finish("Key联动Open/Close Technology", "键联动开合技术", "en"));
        assertEquals("Washing Suggestions",
                TranslationPostProcessor.finish("Washing Suggestions", "洗涤建议", "en"));
    }

    @Test
    @DisplayName("P2-3：中文括号统一映射与 -friend 词形修正")
    void punctuationAndWordForm() {
        assertEquals("(New)", TranslationPostProcessor.clean("【New】"));
        assertEquals("Summer", TranslationPostProcessor.clean("「Summer」"));
        assertEquals("Skin-friendly", TranslationPostProcessor.clean("Skin-friend"));
    }

    @Test
    @DisplayName("P1-1：短标签回退为缩写")
    void finishCompactsShortLabels() {
        assertEquals("FRONT", TranslationPostProcessor.finish("Front View", "正面", "en"));
        assertEquals("REMOTE", TranslationPostProcessor.finish("Remote Control", "遥控", "en"));
        assertEquals("Back Side", TranslationPostProcessor.finish("Back Side", "背景侧面", "en"));
    }

    @Test
    @DisplayName("P1-2：竖排/窄框短词回退")
    void compactForNarrow() {
        assertEquals("LEFT", TranslationPostProcessor.compactForNarrow("左侧", "Left Side", true));
        assertEquals("MANUAL", TranslationPostProcessor.compactForNarrow("说明书", "Instruction Manual", true));
        assertNull(TranslationPostProcessor.compactForNarrow("正面", "FRONT", true));
        assertEquals("SIDE", TranslationPostProcessor.compactForNarrow("侧面", "Side View", false));
    }
}
