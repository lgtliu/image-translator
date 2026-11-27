package com.example.demo.model;

import java.util.List;
import java.util.Map;

/**
 * 翻译接口 {@code POST /api/translate} 的完整响应体。
 *
 * <p>使用 record 定义，字段即 JSON 序列化的键，Spring 会通过 Jackson 自动转成 JSON。</p>
 *
 * <p><b>为什么图片用 Data URL 而不是单独的文件接口：</b>这样前端只需一次请求
 * 就能同时拿到图片和翻译明细，直接把 {@code image} 赋给 {@code <img src>} 即可预览，
 * 下载时也只需把该字符串转成 Blob，无需服务端再提供额外的静态文件服务和清理逻辑。</p>
 *
 * @param image            翻译后的图片，格式为 {@code data:image/png;base64,<...>}
 * @param lines            逐行翻译明细，包含原文、译文与原图坐标
 * @param engine           实际使用的翻译引擎标识
 * @param sourceLang       本次实际采用的源语言代码；当请求为 auto 时这里是自动检测出的结果
 * @param targetLang       本次翻译采用的目标语言代码（如 zh-CN）
 * @param message          面向用户的提示信息：正常完成时是「翻译完成」，
 *                         降级或未识别到文字时给出对应说明
 * @param detectedLanguage 自动检测模式下的可读语言名称（如「English（英文）」）；
 *                         非自动模式为 null，前端据此显示检测提示
 * @param warnings         告警列表（方案表5）：擦除复核、译文回检等可复核项的中文说明
 * @param needsReview      是否存在需人工复核的结果（如某块擦除失败保留了原文）
 * @param timings          各阶段耗时统计（毫秒），键为阶段名（DECODE/LAYOUT/...）
 * @param edit             可编辑会话：底图地址 + 带坐标的文本块，用于改词、改字号后重新导出；
 *                         未产出文本块时为 null
 */
public record TranslateResponse(
        String image,
        List<TranslatedLine> lines,
        String engine,
        String sourceLang,
        String targetLang,
        String message,
        String detectedLanguage,
        List<String> warnings,
        boolean needsReview,
        Map<String, Long> timings,
        EditInfo edit) {

    /** 紧凑构造器：null 值兜底为空集合，避免前端读到 null。 */
    public TranslateResponse {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        timings = timings == null ? Map.of() : Map.copyOf(timings);
    }

    /**
     * 兼容旧调用的构造器：不带告警与耗时信息（视为无告警）。
     */
    public TranslateResponse(String image, List<TranslatedLine> lines, String engine,
                             String sourceLang, String targetLang,
                             String message, String detectedLanguage) {
        this(image, lines, engine, sourceLang, targetLang, message, detectedLanguage,
                List.of(), false, Map.of(), null);
    }
}
