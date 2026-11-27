package com.example.demo.model;

import java.awt.Rectangle;

/**
 * 单行文字的版面结构标注（第三批排版优化）。
 *
 * <p>OCR 只给出「框 + 文本」，段落、换行、对齐、表格单元格这些结构信息
 * 只能由几何关系推断。本对象把这些推断结果显式携带在 {@link OcrLine} 上，
 * 让「合并语义单元」「阅读顺序」「渲染对齐」三个阶段共享同一份判定，
 * 避免各阶段用各自阈值做出互相矛盾的结论。</p>
 *
 * @param paragraphId    所属段落编号，-1 表示不属于任何段落（标题、独立标签等）
 * @param lineInParagraph 在段落内的行序号（从 0 开始）
 * @param alignment      该行在其段落/块内的对齐方式
 * @param tableId        所属表格编号，-1 表示不在表格内
 * @param tableRow       表格内行号（从 0 开始，-1 表示不适用）
 * @param tableCol       表格内列号（从 0 开始，-1 表示不适用）
 * @param regionBounds   段落或块的外接框，用于渲染时锚定对齐；可为空
 */
public record LineStructure(int paragraphId, int lineInParagraph, Alignment alignment,
                            int tableId, int tableRow, int tableCol, Rectangle regionBounds) {

    /** 未标注结构（旧行为：一律左对齐、不分段、不识别表格）。 */
    private static final LineStructure NONE =
            new LineStructure(-1, -1, Alignment.LEFT, -1, -1, -1, null);

    /** 行内对齐方式。 */
    public enum Alignment {
        LEFT, CENTER, RIGHT, JUSTIFY
    }

    public static LineStructure none() {
        return NONE;
    }

    /** 是否为表格单元格。 */
    public boolean inTable() {
        return tableId >= 0;
    }

    /** 是否属于多行段落（用于禁止把正文行合并成一个语义单元）。 */
    public boolean inParagraph() {
        return paragraphId >= 0;
    }

    /** 携带段落信息、保留其余字段。 */
    public LineStructure withParagraph(int id, int lineNo, Rectangle bounds) {
        return new LineStructure(id, lineNo, alignment, tableId, tableRow, tableCol, bounds);
    }

    /** 携带表格单元格信息、保留其余字段。 */
    public LineStructure withCell(int id, int row, int col, Rectangle bounds) {
        return new LineStructure(paragraphId, lineInParagraph, alignment, id, row, col, bounds);
    }

    /** 携带对齐方式、保留其余字段。 */
    public LineStructure withAlignment(Alignment value) {
        return new LineStructure(paragraphId, lineInParagraph, value, tableId, tableRow, tableCol, regionBounds);
    }
}
