package com.example.demo.translate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OCR 原文预处理器测试：覆盖全角、撇号、零宽字符、空白折叠与跳过判定。
 */
class TranslationTextPreprocessorTest {

    @Test
    @DisplayName("clean：全角 ASCII 与表意空格转半角，中文标点保持不变")
    void cleanFullwidth() {
        assertEquals("Welcome", TranslationTextPreprocessor.clean("Ｗｅｌｃｏｍｅ"));
        assertEquals("Hello,world!", TranslationTextPreprocessor.clean("Ｈｅｌｌｏ，ｗｏｒｌｄ！"));
        // U+3000 表意空格 → 普通空格；中文顿号不是全角 ASCII，保持原样
        assertEquals("欢迎 光临、您好", TranslationTextPreprocessor.clean("欢迎　光临、您好"));
    }

    @Test
    @DisplayName("clean：弯引号、反引号统一为 ASCII 单引号")
    void cleanApostrophes() {
        assertEquals("WORLD'S OKAYEST", TranslationTextPreprocessor.clean("WORLD’S OKAYEST"));
        assertEquals("IT'S FINE", TranslationTextPreprocessor.clean("IT`S FINE"));
    }

    @Test
    @DisplayName("clean：零宽字符、BOM、软连字符与控制字符被剔除")
    void cleanInvisibleCharacters() {
        assertEquals("abcd", TranslationTextPreprocessor.clean("a\u200Bbc\u200Cd\u200D"));
        assertEquals("abc", TranslationTextPreprocessor.clean("\uFEFFab\u00ADc\n"));
        assertEquals("", TranslationTextPreprocessor.clean(null));
    }

    @Test
    @DisplayName("clean：连续空白折叠且大小写保留")
    void cleanWhitespace() {
        assertEquals("Hello world", TranslationTextPreprocessor.clean("  Hello \t  world \n "));
        assertEquals("EXIT", TranslationTextPreprocessor.clean("EXIT"));
    }

    @Test
    @DisplayName("isTranslatable：纯数字/纯符号不送模型，含字母才送")
    void isTranslatable() {
        assertTrue(TranslationTextPreprocessor.isTranslatable("Hello"));
        assertTrue(TranslationTextPreprocessor.isTranslatable("你好"));
        assertFalse(TranslationTextPreprocessor.isTranslatable("12345"));
        assertFalse(TranslationTextPreprocessor.isTranslatable("--- !!!"));
        assertFalse(TranslationTextPreprocessor.isTranslatable(""));
        assertFalse(TranslationTextPreprocessor.isTranslatable(null));
    }

    @Test
    @DisplayName("alreadyInTargetLanguage：仅中文目标做可靠跳过，假名/谚文不误判")
    void alreadyInTargetLanguage() {
        assertTrue(TranslationTextPreprocessor.alreadyInTargetLanguage("欢迎光临", "zh-CN"));
        assertFalse(TranslationTextPreprocessor.alreadyInTargetLanguage("欢迎光临", "en"));
        assertFalse(TranslationTextPreprocessor.alreadyInTargetLanguage("New 飞翔 Start", "zh-CN"));
        assertFalse(TranslationTextPreprocessor.alreadyInTargetLanguage("こんにちは", "zh-CN"));
        assertFalse(TranslationTextPreprocessor.alreadyInTargetLanguage("안녕하세요", "zh-CN"));
        assertFalse(TranslationTextPreprocessor.alreadyInTargetLanguage("", "zh-CN"));
    }
}
