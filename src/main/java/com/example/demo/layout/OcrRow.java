package com.example.demo.layout;

import java.awt.Rectangle;

/**
 * 一行文字：保留原始框与字号估计，是排版的唯一依据（方案 2.3 / S2）。
 *
 * @param text        行文本
 * @param bounds      行外接框（原图坐标）
 * @param confidence  识别置信度（0~1）
 * @param glyphHeight 字形高度估计（框高 × 0.62 修正，非框高本身——
 *                    PP-OCR 的框带上下留白，框高通常是字号的 1.4~1.8 倍）
 */
public record OcrRow(String text, Rectangle bounds, float confidence, float glyphHeight) {
}
