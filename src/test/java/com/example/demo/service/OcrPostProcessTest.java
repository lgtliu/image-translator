package com.example.demo.service;

import com.example.demo.config.PpOcrProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 第四批：行首裁字补齐与品类词表纠错的边界用例。 */
class OcrPostProcessTest {

    @Test
    @DisplayName("行首补齐：只接受「多一个汉字 + 原文」且分数不降")
    void leadingCompletionGuard() {
        assertTrue(PpOcrService.acceptsLeadingCompletion("键起飞", "一键起飞", 0.999f, 0.996f));
        assertTrue(PpOcrService.acceptsLeadingCompletion("亮夜航灯", "高亮夜航灯", 0.98f, 0.95f));
        // 补出来的不是汉字（括号/符号/字母）一律拒绝
        assertFalse(PpOcrService.acceptsLeadingCompletion("右侧飞微调", "(右侧飞微调", 0.99f, 0.93f));
        assertFalse(PpOcrService.acceptsLeadingCompletion("键起飞", "1键起飞", 0.99f, 0.99f));
        // 补了不止一个字，或不是「原文前多一字」，拒绝
        assertFalse(PpOcrService.acceptsLeadingCompletion("键起飞", "一键起飞行", 0.99f, 0.99f));
        assertFalse(PpOcrService.acceptsLeadingCompletion("键起飞", "键起", 0.99f, 0.99f));
        // 置信度明显下降，说明候选是另一种猜测，拒绝
        assertFalse(PpOcrService.acceptsLeadingCompletion("键起飞", "一键起飞", 0.999f, 0.86f));
    }

    @Test
    @DisplayName("品类纠错：小字两字形近可修，高置信/含数字不动")
    void domainCorrection() {
        OcrDomainCorrector corrector = new OcrDomainCorrector(new PpOcrProperties());
        assertEquals("使用说明书", corrector.correct("使用设销书", 0.75f));
        assertEquals("使用说明书", corrector.correct("使用议解书", 0.72f));
        // 高置信时认为模型没看错，保持原样
        assertEquals("使用设销书", corrector.correct("使用设销书", 0.99f));
        // 含数字/字母的短串不参与词表替换（规格、编号防串改）
        assertEquals("250毫安", corrector.correct("250毫安", 0.7f));
        assertEquals("USB电线", corrector.correct("USB电线", 0.7f));
    }

    @Test
    @DisplayName("P0-4：大标题异常短串「8X 风」纠正为「洗涤建议」")
    void titleShortPatternCorrection() {
        OcrDomainCorrector corrector = new OcrDomainCorrector(new PpOcrProperties());
        assertEquals("洗涤建议", corrector.correct("8X 风", 0.99f));
        assertEquals("洗涤建议", corrector.correct("8X风", 0.75f));
        assertEquals(" 洗涤建议 ", corrector.correct(" 8X 风 ", 0.99f));
        // 不匹配极窄模式时保持原样
        assertEquals("8X 风测试", corrector.correct("8X 风测试", 0.75f));
    }

    @Test
    @DisplayName("P2-1：数字 1 与「一/些/定」混淆纠正")
    void digitOneConfusion() {
        OcrDomainCorrector corrector = new OcrDomainCorrector(new PpOcrProperties());
        assertEquals("一起", corrector.correct("1一起", 0.99f));
        assertEquals("一些", corrector.correct("1些", 0.99f));
        assertEquals("一定", corrector.correct("1定", 0.99f));
    }

    @Test
    @DisplayName("英文断词：新增品类词表生效，全大写商标不再被切成假词")
    void englishSegmentation() {
        OcrResultRefiner refiner = new OcrResultRefiner(new PpOcrProperties(),
                new com.example.demo.layout.LayoutEngine(
                        new com.example.demo.layout.TextBlockBuilder(new com.example.demo.layout.ScriptDetector()),
                        new com.example.demo.layout.LayoutPlanner(),
                        new com.example.demo.layout.TextPainter(),
                        new com.example.demo.config.LayoutProperties()),
                new com.example.demo.config.LayoutProperties());
        assertEquals("Special rolling", refiner.normalizeText("Specialrolling"));
        assertEquals("Aerial photo", refiner.normalizeText("Aerialphoto"));
        assertEquals("To receive a", refiner.normalizeText("Toreceivea"));
        assertEquals("The rolling", refiner.normalizeText("Therolling"));
        assertEquals("To protect the", refiner.normalizeText("Toprotectthe"));
        assertEquals("Aerial drone", refiner.normalizeText("Aerialdrone"));
        assertEquals("Air pressure", refiner.normalizeText("Airpressure"));
        assertEquals("Take off", refiner.normalizeText("Takeoff"));
        // 中文紧跟「数字+字母」型号要断开，纯数字单位不动
        assertEquals("360°特技 3D 翻滚", refiner.normalizeText("360°特技3D翻滚"));
        assertEquals("6-8分钟续航", refiner.normalizeText("6-8分钟续航"));
        assertEquals("250毫安", refiner.normalizeText("250毫安"));
        // 全大写徽标不做 DP 断词，避免 BESTA → BEST A
        assertEquals("BESTA", refiner.normalizeText("BESTA"));
    }
}
