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
 * @param engine           实际使用的翻译引擎稳定 code
 * @param sourceLang       本次实际采用的源语言代码；当请求为 auto 时这里是自动检测出的结果
 * @param targetLang       本次翻译采用的目标语言代码（如 zh-CN）
 * @param message          面向用户的提示信息
 * @param detectedLanguage 自动检测模式下的可读语言名称
 * @param warnings         告警列表
 * @param needsReview      是否存在需人工复核的结果
 * @param timings          各阶段耗时统计（毫秒），键为阶段名
 * @param edit             可编辑会话；未产出文本块时为 null
 * @param damage           成图损伤检测报告
 * @param stats            P2-2 统计：lines/translated/noop/photoSkipped/erased/skipped/noText
 * @param status           P2-2 状态：ok/no_text/partial
 * @param engineLabel      P2-2 引擎显示名，与稳定 code 分离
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
        EditInfo edit,
        DamageReport damage,
        Map<String, Integer> stats,
        String status,
        String engineLabel) {

    /** 紧凑构造器：null 值兜底，避免前端读到 null。 */
    public TranslateResponse {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        timings = timings == null ? Map.of() : Map.copyOf(timings);
        damage = damage == null ? DamageReport.none(0) : damage;
        stats = stats == null ? Map.of() : Map.copyOf(stats);
        if (status == null || status.isBlank()) {
            status = "ok";
        }
        if (engineLabel == null || engineLabel.isBlank()) {
            engineLabel = engine == null ? "" : engine;
        }
    }

    /** 兼容旧 13 参调用的构造器。 */
    public TranslateResponse(String image, List<TranslatedLine> lines, String engine,
                             String sourceLang, String targetLang, String message,
                             String detectedLanguage, List<String> warnings, boolean needsReview,
                             Map<String, Long> timings, EditInfo edit, DamageReport damage) {
        this(image, lines, engine, sourceLang, targetLang, message, detectedLanguage, warnings,
                needsReview, timings, edit, damage, Map.of(), "ok", engine);
    }

    /**
     * 兼容旧调用的构造器：不带告警、耗时与损伤信息（视为无告警、无损伤）。
     */
    public TranslateResponse(String image, List<TranslatedLine> lines, String engine,
                             String sourceLang, String targetLang,
                             String message, String detectedLanguage) {
        this(image, lines, engine, sourceLang, targetLang, message, detectedLanguage,
                List.of(), false, Map.of(), null, DamageReport.none(0));
    }
}
