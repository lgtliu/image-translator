package com.example.demo.service;

import com.example.demo.model.TranslationOutcome;

import java.util.List;

/**
 * 翻译服务的抽象接口。
 *
 * <p>这是「策略模式」的应用：主流程只认识这个接口，具体是用大模型还是内置词典，
 * 由 {@link SmartTranslationService} 这个组合器在运行时决定。
 * 未来要接入 DeepL、百度翻译等新引擎，只需新增实现类，主流程无需改动。</p>
 */
public interface TranslationService {

    /**
     * 批量翻译文本行。
     *
     * <p><b>核心契约：数量与顺序必须与输入严格一致。</b>因为渲染阶段会按下标把
     * 第 i 条译文放回第 i 个文本框。如果模型少返回一条或多返回一条，
     * 译文就会错位到别的文本框里，因此实现类必须校验数量一致，
     * 不一致时抛异常触发降级。</p>
     *
     * <p>采用「批量」而非「逐行」翻译，是为了让模型看到上下文（例如一行是标题、
     * 下一行是正文），同时也减少网络往返次数。</p>
     *
     * @param texts      原文行列表
     * @param sourceLang 源语言代码（如 eng / chi_sim）
     * @param targetLang 目标语言代码（如 zh-CN / en）
     * @return 译文列表 + 实际使用的引擎标识
     */
    TranslationOutcome translate(List<String> texts, String sourceLang, String targetLang);

    /**
     * P2-2：引擎显示名，与稳定 code（{@link TranslationOutcome#engine()}）分离。
     * 默认返回空串，由流水线回退到稳定 code。
     */
    default String engineLabel() {
        return "";
    }
}
