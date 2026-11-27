package com.example.demo.layout;

import org.springframework.stereotype.Component;

import java.awt.Rectangle;
import java.util.List;

/**
 * 块级书写系统检测（方案 3.4 / S8）。
 *
 * <p>现状问题（P1-01）：语言判定在整图层面统计 CJK 与拉丁字符，
 * 「中文横幅 + 英文标题」的混排图会被整体判成中文，翻译时中→中返回原文，
 * 英文一个词都没动。改造：语言判定下沉到块，Pipeline 只在
 * 「块源语言 ≠ 目标语言」时才翻译该块。</p>
 */
@Component
public class ScriptDetector {

    /** 检测块内字符构成，输出块级源语言。 */
    public String detect(OcrBlock block) {
        int cjk = 0;
        int latin = 0;
        for (OcrRow row : block.rows()) {
            for (char ch : row.text().toCharArray()) {
                if (ch >= 0x2E80 && ch <= 0x9FFF) {
                    cjk++;
                } else if (Character.isLetter(ch) && ch < 0x250) {
                    latin++;
                }
            }
        }
        if (latin >= 3 && cjk <= 1) {
            return "eng";
        }
        if (cjk >= 2 && latin <= 1) {
            return "chi_sim";
        }
        return cjk > 0 && latin > 0 ? "mixed" : "other";
    }

    /**
     * 判定块的角色（方案 3.1 roleOf）。
     *
     * <p>启发式：字形高 ≥ 图高 4% 视为大标题；多行且字形中等为副标题；
     * 单行小框为标签；其余为正文。</p>
     *
     * @param block 块
     * @param imageHeight 图片高度，用于相对尺寸判断
     */
    public BlockRole roleOf(OcrBlock block, int imageHeight) {
        Rectangle bounds = block.bounds();
        if (imageHeight <= 0) {
            return BlockRole.BODY;
        }
        float glyph = block.maxGlyphHeight();
        boolean bigGlyph = glyph >= imageHeight * 0.04;
        if (bigGlyph) {
            return block.rows().size() > 1 ? BlockRole.TITLE : BlockRole.TITLE;
        }
        if (block.rows().size() > 1) {
            return BlockRole.SUBTITLE;
        }
        return bounds.width < imageHeight * 0.3 ? BlockRole.LABEL : BlockRole.BODY;
    }

    /**
     * 把 mixed 块按行拆成两个子块（方案 3.4）：一侧 eng、一侧 chi_sim。
     *
     * @return 拆分后的子块列表（行序保持）；无需拆分时返回仅含原块的列表
     */
    public List<OcrBlock> splitMixed(OcrBlock block) {
        if (!"mixed".equals(block.sourceLang())) {
            return List.of(block);
        }
        List<OcrRow> latinRows = block.rows().stream()
                .filter(r -> r.text().chars().anyMatch(c -> Character.isLetter((char) c) && c < 0x250)
                        && r.text().chars().noneMatch(c -> c >= 0x2E80 && c <= 0x9FFF))
                .toList();
        List<OcrRow> cjkRows = block.rows().stream()
                .filter(r -> r.text().chars().anyMatch(c -> c >= 0x2E80 && c <= 0x9FFF))
                .toList();
        if (latinRows.isEmpty() || cjkRows.isEmpty()
                || latinRows.size() + cjkRows.size() != block.rows().size()) {
            return List.of(block);
        }
        Rectangle latinBounds = union(latinRows);
        Rectangle cjkBounds = union(cjkRows);
        return List.of(
                new OcrBlock(block.id() + "-lat", latinRows, latinBounds, block.role(), "eng"),
                new OcrBlock(block.id() + "-cjk", cjkRows, cjkBounds, block.role(), "chi_sim"));
    }

    private Rectangle union(List<OcrRow> rows) {
        Rectangle out = rows.get(0).bounds();
        for (int i = 1; i < rows.size(); i++) {
            out = out.union(rows.get(i).bounds());
        }
        return out;
    }
}
