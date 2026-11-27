package com.example.demo.layout;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 译文按权重切分的单测：切点在空格/标点处，总字符数守恒。
 */
class TextBudgetSplitterTest {

    @Test
    @DisplayName("按宽度比例切分：总字符数守恒，不停在半个单词中间")
    void splitProportionalAndWordSafe() {
        List<String> parts = TextBudgetSplitter.split("first line and second",
                List.of(400.0, 100.0));
        assertEquals(2, parts.size());
        String rejoined = String.join(" ", parts).replaceAll("\\s+", " ").trim();
        assertEquals("first line and second", rejoined);
        for (String part : parts) {
            assertEquals(part.trim(), part);
        }
    }

    @Test
    @DisplayName("中文按标点/字符切分")
    void splitChinese() {
        List<String> parts = TextBudgetSplitter.split("年度公益证书，感谢您的支持。",
                List.of(1.0, 1.0));
        assertEquals(2, parts.size());
        assertEquals("年度公益证书，感谢您的支持。".length(),
                (parts.get(0) + parts.get(1)).length());
    }

    @Test
    @DisplayName("单段与空输入")
    void edgeCases() {
        assertEquals(List.of("全部译文"), TextBudgetSplitter.split("全部译文", List.of(1.0)));
        assertEquals(List.of("", ""), TextBudgetSplitter.split("", List.of(1.0, 1.0)));
    }

    @Test
    @DisplayName("按阅读顺序拼接：跨中英文补空格，纯中文直连")
    void joinRules() {
        assertEquals("New Start", TextBudgetSplitter.join("New", "Start"));
        assertEquals("凌云飞剑", TextBudgetSplitter.join("凌云", "飞剑"));
        assertEquals("第 3 名", TextBudgetSplitter.join("第", "3 名"));
    }
}
