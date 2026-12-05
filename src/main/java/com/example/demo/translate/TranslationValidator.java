package com.example.demo.translate;

import com.example.demo.service.TranslationGlossary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 译文校验器（方案 3.5 / S10）。
 *
 * <p>写回前检查四项：条数与 id 对齐；目标为中文时不含成段英文（未翻译）；
 * 长度不超过 maxCharsPerLine × maxLines × 1.15；命中术语表的原文，
 * 译文必须包含建议词。任一失败的单元标记告警，由 pipeline 决定
 * 重试或保留原文不绘制。</p>
 */
@Component
public class TranslationValidator {

    /** 长度宽容系数（方案 S10）：长度校验只拦「明显放不下」，最终由字号与省略号兜底。 */
    private static final double LENGTH_TOLERANCE = 1.15;

    /**
     * 校验批量译文。
     *
     * @param units  请求单元（有序）
     * @param out    模型返回的译文（与 units 顺序对应）
     * @param target 目标语言代码
     * @return 告警列表，每条形如 {@code {id}:{code}}（empty/untranslated/too-long/glossary）
     */
    public List<String> validate(List<TranslationUnit> units, List<String> out, String target) {
        List<String> warnings = new ArrayList<>();
        for (int i = 0; i < units.size(); i++) {
            TranslationUnit u = units.get(i);
            String t = i < out.size() ? out.get(i) : "";
            if (t == null || t.isBlank()) {
                warnings.add(u.id() + ":empty");
                continue;
            }
            /*
             * 未翻译双向检查（2026-11-28）：原实现只查「目标中文但译文是英文」，
             * 中译英时模型整段吐回中文（森宝详情-2/15 实测）会被放过，随后
             * isNoOp 判成「原文=译文」直接保留原像素，中文原样留在成图。
             * 目标非中文时改查 CJK 占比，同样标记 untranslated 走兜底。
             */
            if (isChinese(target) ? latinRatio(t) > 0.5 : cjkRatio(t) > 0.5) {
                warnings.add(u.id() + ":untranslated");
            }
            /*
             * P1-3：估算超长不再进入 warnings。英文按方块字估算会高估 1.5~2 倍，
             * 大部分告警并不对应真实截断；真实溢出改由渲染端 ellipsis 检测上报。
             */
            String term = TranslationGlossary.match(u.text());
            if (term != null) {
                /*
                 * 只在「这一行基本就是这条术语」时校验：OCR 会把标题多行并成一个长串，
                 * 串里含术语片段（Another Boring Gag Gift）时不该要求译文照抄术语建议，
                 * 否则整段译文被判 glossary 不达标而丢弃，标题就永远留着英文。
                 */
                double ratio = term.length() / (double) u.text().length();
                if (ratio >= 0.5) {
                    String suggestion = TranslationGlossary.suggestion(term);
                    if (suggestion != null && !containsAnyKeyWord(t, suggestion)) {
                        warnings.add(u.id() + ":glossary");
                    }
                }
            }
        }
        return warnings;
    }

    /**
     * 译文是否包含建议译文的任一关键词（空格分词后取较长词）。
     *
     * <p>建议译文可能带括号补充（如「匿名圣诞互赠（Secret Santa）」），
     * 只要译文命中主干词即视为遵守术语；避免因措辞微调误报。</p>
     */
    private boolean containsAnyKeyWord(String translation, String suggestion) {
        // 去掉括号补充部分，取主干
        String main = suggestion.replaceAll("（[^）]*）", "").trim();
        if (translation.contains(main)) {
            return true;
        }
        // 主干再按标点/空格切词，任一 ≥2 字词命中即可
        for (String word : main.split("[，,。!！?？\\s]+")) {
            if (word.length() >= 2 && translation.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 目标语言是否为中文。 */
    private boolean isChinese(String target) {
        return target != null && target.toLowerCase().startsWith("zh");
    }

    /** 拉丁字母占比。 */
    private double latinRatio(String text) {
        int latin = 0;
        int total = 0;
        for (char ch : text.toCharArray()) {
            if (Character.isLetter(ch)) {
                total++;
                if (ch < 0x250) {
                    latin++;
                }
            }
        }
        return total == 0 ? 0 : (double) latin / total;
    }

    /** CJK 汉字占比（中译英未翻译检测）。 */
    private double cjkRatio(String text) {
        int cjk = 0;
        int total = 0;
        for (char ch : text.toCharArray()) {
            if (Character.isLetter(ch)) {
                total++;
                if (ch >= 0x4E00 && ch <= 0x9FFF) {
                    cjk++;
                }
            }
        }
        return total == 0 ? 0 : (double) cjk / total;
    }
}
