package com.example.demo.model;

import java.util.List;

/**
 * 翻译服务的统一返回结果。
 *
 * <p>这里使用 Java 的 record（记录类），编译器会自动生成构造器、getter、
 * equals/hashCode 和 toString，适合作为不可变的数据载体。</p>
 *
 * <p>之所以额外携带一个 {@code engine} 字段，是因为本项目有两条翻译路径：
 * 本地/云端大模型和内置示例词典。前端需要根据实际使用的引擎给出不同的提示
 * （例如降级到词典时提醒用户「翻译可能不完整」），因此必须把引擎信息一路传到响应里。</p>
 *
 * @param translations 译文列表，数量与顺序必须和输入原文一一对应，
 *                     这样渲染阶段才能按下标把译文放回原来的文本框
 * @param engine       实际使用的引擎标识，如 {@code local-model}、{@code demo-dictionary}
 */
public record TranslationOutcome(List<String> translations, String engine) {
}
