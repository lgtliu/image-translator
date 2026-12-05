package com.example.demo.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * isNoOp 语言方向守卫（2026-11-28，森宝详情-2/15 中文残留）。
 *
 * <p>现场：中译英时模型把整段中文原样吐回，旧 isNoOp 只看「原文=译文」，
 * 判为无需翻译 → 不擦不画 → 中文原样留在成图。修复后 isNoOp 接收目标语言，
 * 中文原文 + 非中文目标时一律不判 no-op，强制走擦除流程。</p>
 */
class NoOpLanguageGuardTest {

    private boolean isNoOp(String original, String translated, String target) throws Exception {
        Method m = ImageTranslationPipeline.class.getDeclaredMethod(
                "isNoOp", String.class, String.class, String.class);
        m.setAccessible(true);
        // 纯函数式判定，用 Mockito 造一个不需要真实依赖的实例即可
        return (Boolean) m.invoke(mock(ImageTranslationPipeline.class), original, translated, target);
    }

    @Test
    @DisplayName("中译英：原文=译文且是中文 -> 不再判 no-op（强制擦除）")
    void chineseToEnglishSameTextIsNotNoOp() throws Exception {
        String zh = "轰-20，是我国在研发中的新型远程战略轰炸机";
        assertFalse(isNoOp(zh, zh, "en"), "中文原文中译英原样返回必须强制擦除");
        assertFalse(isNoOp(zh, "", "en"), "译文中译英被清空也必须擦除，不能留中文");
        assertFalse(isNoOp(zh, zh, "en-US"));
    }

    @Test
    @DisplayName("英译中：原文=译文且是英文 -> 仍判 no-op（保留原像素）")
    void englishToChineseSameTextStaysNoOp() throws Exception {
        assertTrue(isNoOp("AERIAL PHOTO", "AERIAL PHOTO", "zh-CN"));
        assertTrue(isNoOp("", "", "zh-CN"));
    }

    @Test
    @DisplayName("英译英：原文=译文 -> 仍判 no-op（设计行为）")
    void englishToEnglishSameTextStaysNoOp() throws Exception {
        assertTrue(isNoOp("CARE TIPS", "CARE TIPS", "en"));
        assertTrue(isNoOp("TB001", "TB001", "en"));
    }

    @Test
    @DisplayName("正常翻译：原文!=译文 -> 不是 no-op")
    void realTranslationIsNotNoOp() throws Exception {
        assertFalse(isNoOp("购物须知", "Shopping Guide", "en"));
        assertFalse(isNoOp("Build MINI Base", "建造迷你基地", "zh-CN"));
    }
}
