package com.example.demo.translate;

import com.example.demo.layout.BlockRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 译文校验器与术语表单元测试（方案阶段3 / S10 + 表4）。
 */
class TranslationValidatorTest {

    private final TranslationValidator validator = new TranslationValidator();

    private static TranslationUnit unit(String id, String text, int maxChars, int maxLines) {
        return new TranslationUnit(id, BlockRole.BODY, text, maxChars, maxLines);
    }

    @Test
    @DisplayName("S10 校验：空译文、未翻译、术语未命中告警；估算超长不再告警")
    void validateWarnings() {
        List<TranslationUnit> units = List.of(
                unit("u0", "White Elephant", 10, 2),
                unit("u1", "KEEP OPENING", 10, 1),
                unit("u2", "One Laugh", 3, 1),
                unit("u3", "Have fun", 10, 1));
        List<String> out = List.of(
                "",                    // u0: empty
                "KEEP OPENING",        // u1: untranslated（目标中文但全是拉丁）
                "这是一个非常非常长超出预算的译文，绝对放不下",  // u2: P1-3 起估算超长不告警
                "只笑一次");            // u3: glossary（One Laugh 命中，应含「只笑一次」——已含，通过）

        List<String> warnings = validator.validate(units, out, "zh-CN");
        assertTrue(warnings.contains("u0:empty"), warnings.toString());
        assertTrue(warnings.contains("u1:untranslated"), warnings.toString());
        assertFalse(warnings.contains("u2:too-long"), "估算超长不应进入 warnings：" + warnings);
        assertFalse(warnings.contains("u3:glossary"), "包含建议译文不应告警：" + warnings);
    }

    @Test
    @DisplayName("中译英未翻译检测：模型原样吐回中文段落必须告警（2026-11-28）")
    void untranslatedChineseToEnglishWarns() {
        List<TranslationUnit> units = List.of(
                unit("u0", "轰-20，是我国在研发中的新型远程战略轰炸机", 40, 2),
                unit("u1", "双尾蝎无人机具备强大的武器系统和作战能力", 60, 4),
                unit("u2", "Build MINI Base Preparation Scene", 40, 2));
        List<String> out = List.of(
                "轰-20，是我国在研发中的新型远程战略轰炸机",  // 原样吐回中文 -> untranslated
                "The TB-020 UAV has powerful weapon systems",  // 正常英文 -> 通过
                "Build MINI Base Preparation Scene");          // 原文已是英文 -> 不告警
        List<String> warnings = validator.validate(units, out, "en");
        assertTrue(warnings.contains("u0:untranslated"), warnings.toString());
        assertFalse(warnings.contains("u1:untranslated"), warnings.toString());
        assertFalse(warnings.contains("u2:untranslated"), warnings.toString());
    }

    @Test
    @DisplayName("P0-04 术语回检：White Elephant 译文不含建议词时告警")
    void glossaryMismatchWarns() {
        List<TranslationUnit> units = List.of(unit("u0", "White Elephant Gift Swap", 20, 2));
        // 旧错误译法「白象交换」必须被告警拦截
        assertTrue(validator.validate(units, List.of("白象交换"), "zh-CN")
                .contains("u0:glossary"));
        // 新建议译法通过
        assertFalse(validator.validate(units, List.of("白象礼物交换"), "zh-CN")
                .contains("u0:glossary"));
    }

    @Test
    @DisplayName("表4 术语修订：旧错误译法已从术语表中移除")
    void glossaryRevisedEntries() {
        // 旧错误译法不再是任何条目的建议译文
        for (String[] entry : new String[][]{
                {"White Elephant"}, {"Secret Santa"}, {"WORLD'S OKAYEST PERSON"},
                {"Swap Laugh = Repeat!"}, {"Made For The Friend Group"}, {"One Laugh"}}) {
            String suggestion = com.example.demo.service.TranslationGlossary.suggestion(
                    com.example.demo.service.TranslationGlossary.match(entry[0]));
            assertTrue(suggestion != null && !suggestion.contains("白象交换")
                            && !suggestion.contains("秘密圣诞老人"),
                    entry[0] + " 的建议译文仍是旧错误译法：" + suggestion);
        }
        // 六条术语全部可命中且给出建议译文
        for (String phrase : new String[]{
                "White Elephant", "Secret Santa", "WORLD'S OKAYEST PERSON",
                "Swap Laugh = Repeat!", "Made For The Friend Group", "One Laugh"}) {
            assertTrue(com.example.demo.service.TranslationGlossary.match(phrase) != null,
                    "术语未命中：" + phrase);
        }
    }

    @Test
    @DisplayName("非中文目标语言不做「未翻译」判定")
    void nonChineseTargetSkipsUntranslatedCheck() {
        List<TranslationUnit> units = List.of(unit("u0", "你好", 10, 1));
        assertTrue(validator.validate(units, List.of("hello"), "en-US").isEmpty(),
                "英译英方向不应产生 untranslated 告警");
    }
}
