package com.example.demo.model;

import java.util.List;

/**
 * 前端初始化接口 {@code GET /api/config} 的响应体。
 *
 * <p>把「后端当前支持什么」集中一次性告诉前端，避免把语言列表、引擎名称等
 * 信息硬编码在 JavaScript 里。这样当用户往 tessdata 目录新增了
 * {@code chi_sim.traineddata}，刷新页面后「源语言」下拉框会自动多出中文选项，
 * 无需改动前端代码。</p>
 *
 * @param sourceLanguages       可选的源语言列表，由 OCR 服务根据已安装的
 *                              traineddata 文件动态生成，因此可能只有英文
 * @param targetLanguages       可选的目标语言列表，由后端常量定义
 * @param translationEngine     当前配置的翻译引擎描述，用于页面右上角徽标展示
 * @param translationConfigured 模型翻译是否可用；为 false 时徽标变色，
 *                              提示用户当前处于示例词典降级模式
 * @param jobsEnabled           异步任务接口是否启用；true 时前端走 /api/jobs 任务模式
 *                              （进度条 + 可取消），false 时走同步 /api/translate
 */
public record AppConfigResponse(
        List<LanguageOption> sourceLanguages,
        List<LanguageOption> targetLanguages,
        String translationEngine,
        boolean translationConfigured,
        boolean jobsEnabled) {

    /**
     * 语言下拉框的一个选项。
     *
     * @param code  传给后端的语言代码，如 {@code eng}、{@code zh-CN}
     * @param label 界面上展示给用户看的文字，如 {@code English（英文）}
     */
    public record LanguageOption(String code, String label) {
    }
}
