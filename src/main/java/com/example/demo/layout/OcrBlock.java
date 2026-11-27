package com.example.demo.layout;

import java.awt.Rectangle;
import java.util.List;

/**
 * 语义块：可整体翻译，但按行绘制（方案 2.3 / S2）。
 *
 * <p>关键约束：一个 OcrBlock 可以整体翻译，但绘制必须回到它的行槽位；
 * 一个块的所有行共享同一字号区间，不允许某一行单独放大到覆盖邻块。</p>
 *
 * @param id         块标识（如 b0、b1…），翻译请求与结果回填对齐用
 * @param rows       块内原始行（顺序即阅读顺序）
 * @param bounds     块外接框
 * @param role       视觉角色
 * @param sourceLang 块级源语言（eng / chi_sim / other / mixed，见 ScriptDetector）
 */
public record OcrBlock(String id, List<OcrRow> rows, Rectangle bounds,
                       BlockRole role, String sourceLang) {

    /** 块整体文本（行间以空格连接），供翻译上下文使用。 */
    public String text() {
        return rows.stream().map(OcrRow::text).reduce((a, b) -> a + " " + b).orElse("");
    }

    /** 块内最大字形高度，是全块字号上限的基准。 */
    public float maxGlyphHeight() {
        return (float) rows.stream().mapToDouble(OcrRow::glyphHeight).max().orElse(12);
    }
}
