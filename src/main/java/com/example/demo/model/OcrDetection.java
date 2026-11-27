package com.example.demo.model;

import java.util.List;

/**
 * 自动源语言检测的返回结果。
 *
 * <p>检测过程本身就要对每种候选语言跑一次 OCR，因此这里顺带把胜出语言的
 * 识别结果（文本行）一起返回，供主流程直接复用，避免「先检测、再识别」造成
 * 同一张图片被 OCR 两遍的额外开销。</p>
 *
 * @param language 检测出的 Tesseract 语言代码，如 {@code eng}、{@code chi_sim}
 * @param lines    使用该语言识别出的文本行，按阅读顺序排列
 */
public record OcrDetection(String language, List<OcrLine> lines) {
}
