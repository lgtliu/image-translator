package com.example.demo.translate;

import com.example.demo.layout.BlockRole;

/**
 * 结构化翻译请求单元（方案 3.5 / S9）。
 *
 * <p>现在传给模型的不再是扁平字符串数组：模型需要知道该行属于什么角色、
 * 每行最多放几个字，才能在生成阶段就约束长度，而不是等渲染阶段才发现放不下。</p>
 *
 * @param id              单元标识（与 OCR 行一一对应）
 * @param role            块角色（TITLE/LABEL 的长度约束更强）
 * @param text            原文
 * @param maxCharsPerLine 每行最大字符数（按行框宽与字号估算）
 * @param maxLines        最大行数
 */
public record TranslationUnit(String id, BlockRole role, String text,
                              int maxCharsPerLine, int maxLines) {
}
