package com.example.demo.layout;

import org.springframework.stereotype.Component;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Shape;
import java.awt.font.TextAttribute;
import java.util.ArrayList;
import java.util.List;

/**
 * 槽位绘制器（方案 3.3 / S7）。
 *
 * <p>三重保护对应 P0-02/P0-03：</p>
 * <ol>
 *   <li><b>字号封顶</b>：在 [minFont, capFont] 内二分字号，换行后同时校验宽高；</li>
 *   <li><b>禁止水平压缩</b>：到下限仍放不下时在词边界截断加省略号，
 *       保证「框内完整、语义可读」，不再把字压扁；</li>
 *   <li><b>clip 保护</b>：绘制前裁剪到槽位框，绝不画出自己的框、不压邻块。</li>
 * </ol>
 */
@Component
public class TextPainter {

    /**
     * 绘制结果：P1-3 用 {@code overflow} 区分「估算可能超长」与「渲染端真实截断」。
     *
     * @param fontSize 实际字号
     * @param overflow 是否在最小字号下仍放不下并触发省略号/首行截断
     */
    public record PaintResult(float fontSize, boolean overflow) {
    }

    /** 缺字形时的备用字体链（方案 3.3：Microsoft YaHei → SimHei → Arial Unicode MS → Noto Sans CJK SC）。 */
    private static final String[] FALLBACK_FONTS = {
            "Microsoft YaHei", "SimHei", "Arial Unicode MS", "Noto Sans CJK SC"
    };

    /** 是否在放不下时截断加省略号（方案表6 layout.ellipsis）。 */
    private final boolean ellipsis;

    public TextPainter(boolean ellipsis) {
        this.ellipsis = ellipsis;
    }

    public TextPainter() {
        this(true);
    }

    /**
     * 在槽位内绘制译文（S7 paint）。
     *
     * @param g    画笔（已开启抗锯齿）
     * @param text 译文
     * @param slot 槽位
     * @param fg   前景色
     * @param base 基准字体（字号会被覆盖）
     * @return 实际使用的字号（供回归断言字号/原行高）
     */
    public float paint(Graphics2D g, String text, TextSlot slot, Color fg, Font base) {
        return paintDetailed(g, text, slot, fg, base).fontSize();
    }

    /**
     * 与 {@link #paint} 同一套绘制逻辑，额外返回真实是否发生省略号/首行截断。
     *
     * <p>P1-3：告警只在真正截断时发出，避免估算式 too-long 泛滥。</p>
     */
    public PaintResult paintDetailed(Graphics2D g, String text, TextSlot slot, Color fg, Font base) {
        String safe = sanitize(text, base);
        if (safe.isBlank()) {
            return new PaintResult(0f, false);
        }
        float lo = slot.minFont();
        float hi = slot.capFont();
        Font best = null;
        List<String> bestLines = null;
        while (hi - lo > 0.5f) {
            float mid = (lo + hi) / 2;
            Font f = pickDisplayable(base, safe, mid);
            FontMetrics fm = g.getFontMetrics(f);
            List<String> lines = wrap(safe, fm, slot.width());
            if (lines.size() <= slot.maxLines()
                    && lines.size() * fm.getHeight() <= slot.bounds().height) {
                best = f;
                bestLines = lines;
                lo = mid;
            } else {
                hi = mid;
            }
        }
        boolean overflow = false;
        if (best == null) {
            // 下限仍放不下：省略号收尾，不水平压缩
            overflow = true;
            best = pickDisplayable(base, safe, slot.minFont());
            FontMetrics fm = g.getFontMetrics(best);
            bestLines = ellipsis
                    ? ellipsize(safe, fm, slot.width(), slot.maxLines())
                    : List.of(firstLine(safe, fm, slot.width()));
        }

        Shape oldClip = g.getClip();
        g.clip(slot.bounds());                       // 绝不画出自己的框
        try {
            g.setFont(best);
            g.setColor(fg);
            FontMetrics fm = g.getFontMetrics(best);
            int blockHeight = bestLines.size() * fm.getHeight();
            int baseline = slot.bounds().y
                    + Math.max(0, (slot.bounds().height - blockHeight) / 2)
                    + fm.getAscent();
            int left = slot.bounds().x + 3;
            for (int i = 0; i < bestLines.size(); i++) {
                String line = bestLines.get(i);
                int x = switch (slot.alignment()) {
                    case CENTER -> Math.max(left, left + (slot.width() - fm.stringWidth(line)) / 2);
                    case RIGHT -> Math.max(left, left + slot.width() - fm.stringWidth(line));
                    default -> left;
                };
                g.drawString(line, x, baseline + i * fm.getHeight());
            }
        } finally {
            g.setClip(oldClip);
        }
        return new PaintResult(best.getSize2D(), overflow);
    }

    /**
     * 选择能显示文本全部字符的字体：缺字形则沿备用字体链换，
     * 仍缺则剔除该字符（P0-04 黑色缺字形块的根治）。
     */
    private Font pickDisplayable(Font base, String text, float size) {
        Font candidate = base.deriveFont(size);
        if (candidate.canDisplayUpTo(text) == -1) {
            return candidate;
        }
        for (String name : FALLBACK_FONTS) {
            Font fallback = new Font(name, Font.PLAIN, 12).deriveFont(size);
            if (fallback.canDisplayUpTo(text) == -1) {
                return fallback;
            }
        }
        // 全部缺字形：剔除无法显示的字符后用基准字体
        StringBuilder sb = new StringBuilder(text.length());
        for (char ch : text.toCharArray()) {
            if (candidate.canDisplay(ch)) {
                sb.append(ch);
            }
        }
        return candidate;
    }

    /** 剔除代理对、私有区等必然渲染异常的字符。 */
    private String sanitize(String text, Font font) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length());
        for (char ch : text.toCharArray()) {
            if (ch == '\n' || ch == '\r' || ch == '\t') {
                sb.append(' ');
                continue;
            }
            if (ch < 0x20) {
                continue;
            }
            if (Character.isSurrogate(ch) || (ch >= 0xE000 && ch <= 0xF8FF) || ch >= 0x1F000) {
                continue;
            }
            sb.append(ch);
        }
        return sb.toString().replaceAll("\\s{2,}", " ").trim();
    }

    /** 按最大宽度折行（中文逐字符，英文保词完整），与渲染服务同口径。 */
    private List<String> wrap(String text, FontMetrics fm, int maxWidth) {
        String value = text.strip();
        if (fm.stringWidth(value) <= maxWidth) {
            return List.of(value);
        }
        List<String> result = new ArrayList<>();
        boolean cjk = value.chars().anyMatch(c -> c >= 0x2E80 && c <= 0x9FFF);
        if (cjk) {
            StringBuilder line = new StringBuilder();
            for (char ch : value.toCharArray()) {
                if (fm.stringWidth(line.toString() + ch) > maxWidth && !line.isEmpty()) {
                    result.add(line.toString());
                    line.setLength(0);
                }
                line.append(ch);
            }
            if (!line.isEmpty()) {
                result.add(line.toString());
            }
        } else {
            StringBuilder line = new StringBuilder();
            for (String word : value.split("\\s+")) {
                String candidate = line.isEmpty() ? word : line + " " + word;
                if (fm.stringWidth(candidate) > maxWidth && !line.isEmpty()) {
                    result.add(line.toString());
                    line.setLength(0);
                    line.append(word);
                } else {
                    line.setLength(0);
                    line.append(candidate);
                }
            }
            if (!line.isEmpty()) {
                result.add(line.toString());
            }
        }
        return result.isEmpty() ? List.of(value) : result;
    }

    /** 词边界截断 + 省略号，行数不超过 maxLines。 */
    private List<String> ellipsize(String text, FontMetrics fm, int maxWidth, int maxLines) {
        List<String> lines = wrap(text, fm, maxWidth);
        if (lines.size() <= maxLines) {
            return lines;
        }
        List<String> result = new ArrayList<>(lines.subList(0, maxLines));
        String last = result.get(maxLines - 1);
        String dots = "...";
        while (!last.isEmpty() && fm.stringWidth(last + dots) > maxWidth) {
            last = last.substring(0, last.length() - 1);
        }
        result.set(maxLines - 1, last + dots);
        return result;
    }

    /** 不启用省略号时的兜底：只保留第一行能放下的内容。 */
    private String firstLine(String text, FontMetrics fm, int maxWidth) {
        StringBuilder line = new StringBuilder();
        for (char ch : text.toCharArray()) {
            if (fm.stringWidth(line.toString() + ch) > maxWidth) {
                break;
            }
            line.append(ch);
        }
        return line.toString();
    }
}
