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
    @DisplayName("S10 四项校验：空译文、未翻译、超长、术语未命中分别告警")
    void validateWarnings() {
        List<TranslationUnit> units = List.of(
                unit("u0", "White Elephant", 10, 2),
                unit("u1", "KEEP OPENING", 10, 1),
                unit("u2", "One Laugh", 3, 1),
                unit("u3", "Have fun", 10, 1));
        List<String> out = List.of(
                "",                    // u0: empty
                "KEEP OPENING",        // u1: untranslated（目标中文但全是拉丁）
                "这是一个非常非常长超出预算的译文，绝对放不下",  // u2: too-long
                "只笑一次");            // u3: glossary（One Laugh 命中，应含「只笑一次」——已含，通过）

        List<String> warnings = validator.validate(units, out, "zh-CN");
        assertTrue(warnings.contains("u0:empty"), warnings.toString());
        assertTrue(warnings.contains("u1:untranslated"), warnings.toString());
        assertTrue(warnings.contains("u2:too-long"), warnings.toString());
        assertFalse(warnings.contains("u3:glossary"), "包含建议译文不应告警：" + warnings);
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
