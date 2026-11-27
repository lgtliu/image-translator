package com.example.demo.layout;

import com.example.demo.config.LayoutProperties;
import com.example.demo.model.LineStructure;
import com.example.demo.model.OcrLine;
import org.springframework.stereotype.Component;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 版面结构分析器（第三批排版优化）。
 *
 * <p>在「过滤 → 去重 → 合并」之间插入一次几何分析，把 OCR 只有坐标的文本行
 * 标注成：表格单元格、段落行、段落内对齐方式。下游三个消费者共享这些标注：</p>
 * <ol>
 *   <li>{@code OcrResultRefiner}：不同表格列不合并、同一段落的行不合并（保留换行）；</li>
 *   <li>{@code ReadingOrder}：表格区域强制行序，不被误判成双栏；</li>
 *   <li>{@code LayoutPlanner/TextPainter}：右对齐/居中的译文缩短后仍锚在右侧/中间。</li>
 * </ol>
 *
 * <p>分析只读几何信息，不调用模型、不改文本；所有阈值可通过
 * {@code image-translation.layout.structure-*} 配置，关闭后完全退回第二批行为。</p>
 */
@Component
public class StructureAnalyzer {

    /** 表格列数上限：超过 8 列的多是密集报表，按普通行处理更稳。 */
    private static final int MAX_COLUMNS = 8;

    private final boolean enabled;
    private final int paragraphMinLines;
    private final boolean tableDetection;
    private final int tableMinRows;
    /** 是否把居中/大字号标题也标为段落（逐行独立翻译）。 */
    private final boolean paragraphIncludeTitles;

    @org.springframework.beans.factory.annotation.Autowired
    public StructureAnalyzer(LayoutProperties properties) {
        this(properties.isStructureEnabled(), properties.getParagraphMinLines(),
                properties.isTableDetection(), properties.getTableMinRows(),
                properties.isParagraphIncludeTitles());
    }

    /** 默认参数（供单测与非 Spring 场景使用）。 */
    public StructureAnalyzer() {
        this(true, 3, true, 2, false);
    }

    StructureAnalyzer(boolean enabled, int paragraphMinLines,
                      boolean tableDetection, int tableMinRows, boolean paragraphIncludeTitles) {
        this.enabled = enabled;
        this.paragraphMinLines = Math.max(2, paragraphMinLines);
        this.tableDetection = tableDetection;
        this.tableMinRows = Math.max(2, tableMinRows);
        this.paragraphIncludeTitles = paragraphIncludeTitles;
    }

    /** 结构分析结果：带标注的行 + 识别出的表格网格。 */
    public record StructureResult(List<OcrLine> lines, List<TableGrid> tables) {

        /** 该框是否为某个表格的单元格（用于保留单字单元格、禁止跨列合并）。 */
        public boolean isTableCell(Rectangle box) {
            for (TableGrid table : tables) {
                if (table.contains(box)) {
                    return true;
                }
            }
            return false;
        }

        /** 属于表格的行数占比。 */
        public double tableLineRatio(List<OcrLine> lines) {
            if (lines == null || lines.isEmpty()) {
                return 0;
            }
            int inTable = 0;
            for (OcrLine line : lines) {
                if (isTableCell(line.getBounds())) {
                    inTable++;
                }
            }
            return (double) inTable / lines.size();
        }
    }

    /**
     * 分析结构并返回带标注的新行列表（输入顺序保持不变）。
     *
     * @param lines 已过滤、尚未合并的行
     * @return 结构分析结果
     */
    public StructureResult analyze(List<OcrLine> lines) {
        List<OcrLine> input = lines == null ? List.of() : lines;
        if (!enabled || input.isEmpty()) {
            return new StructureResult(input, List.of());
        }
        List<OcrLine> byPosition = new ArrayList<>(input);
        byPosition.sort(Comparator
                .comparingInt((OcrLine line) -> line.getBounds().y)
                .thenComparingInt(line -> line.getBounds().x));

        List<TableGrid> tables = tableDetection ? detectTables(byPosition) : List.of();
        List<OcrLine> marked = markTableCells(input, tables);
        marked = markParagraphs(marked, tables, medianHeight(input));
        return new StructureResult(marked, tables);
    }

    // ==================== 表格 ====================

    /** 按 y 聚类成行、按 x 聚类成列，识别「无边框表格」。 */
    private List<TableGrid> detectTables(List<OcrLine> lines) {
        if (lines.size() < tableMinRows * 2) {
            return List.of();
        }
        double medianH = medianHeight(lines);
        List<List<OcrLine>> rows = clusterRows(lines, medianH);
        if (rows.size() < tableMinRows) {
            return List.of();
        }

        // 候选行：至少两个单元格。横向间隙是"短单元格表格"的信号，但不是必须：
        // 满格表格（单元格文字占满列带）没有明显间隙，靠行间距与列对齐判定。
        List<List<OcrLine>> candidates = new ArrayList<>();
        for (List<OcrLine> row : rows) {
            List<OcrLine> cells = new ArrayList<>(row);
            cells.sort(Comparator.comparingInt(line -> line.getBounds().x));
            if (cells.size() >= 2) {
                candidates.add(cells);
            }
        }
        if (candidates.size() < tableMinRows) {
            return List.of();
        }

        // 把各行的单元格左缘聚成列带
        List<Integer> starts = clusterX(candidates, medianH);
        if (starts.size() < 2 || starts.size() > MAX_COLUMNS) {
            return List.of();
        }
        Rectangle content = union(candidates.stream().flatMap(List::stream).toList());
        List<int[]> columns = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            int left = starts.get(i);
            int right = i + 1 < starts.size() ? starts.get(i + 1) : content.x + content.width;
            if (right - left >= Math.max(8, medianH * 0.5)) {
                columns.add(new int[]{left, right});
            }
        }
        if (columns.size() < 2) {
            return List.of();
        }

        // 每一候选行至少落在两个不同列；且至少有一列的单元格明显窄于列带（区别于双栏正文）
        List<List<OcrLine>> gridRows = new ArrayList<>();
        boolean narrowCell = false;
        for (List<OcrLine> cells : candidates) {
            java.util.Set<Integer> used = new java.util.HashSet<>();
            for (OcrLine cell : cells) {
                int column = columnOf(cell.getBounds(), columns);
                if (column < 0) {
                    continue;
                }
                used.add(column);
                int[] range = columns.get(column);
                if (cell.getBounds().width <= (range[1] - range[0]) * 0.8) {
                    narrowCell = true;
                }
            }
            if (used.size() >= 2) {
                gridRows.add(cells);
            }
        }
        if (gridRows.size() < tableMinRows) {
            return List.of();
        }

        List<Rectangle> bands = new ArrayList<>();
        for (List<OcrLine> row : gridRows) {
            Rectangle band = union(row);
            bands.add(new Rectangle(content.x, band.y, content.width, Math.max(1, band.height)));
        }
        if (!narrowCell && !isFullGrid(gridRows, bands, medianH)) {
            return List.of();
        }
        return List.of(new TableGrid(0, content, columns, bands));
    }

    /**
     * 满格表格判据。
     *
     * <p>≥3 行：行间距明显大于正文行距（≥0.55 倍行高）且各行高度接近。
     * 连续排版的双栏正文行距通常只有 0.2~0.4 倍行高，不会误判。</p>
     *
     * <p>2 行：几何上与"两行双栏正文"无法区分，改用表格相似度评分——
     * 表头式短标签、数值/货币/日期单元格为正分，句末标点或长句为否决项。</p>
     */
    private boolean isFullGrid(List<List<OcrLine>> gridRows, List<Rectangle> bands,
                               double medianH) {
        int minH = bands.stream().mapToInt(b -> b.height).min().orElse(0);
        int maxH = bands.stream().mapToInt(b -> b.height).max().orElse(0);
        if (maxH - minH > medianH * 0.45) {
            return false;
        }
        if (bands.size() == 2) {
            int gap = bands.get(1).y - (bands.get(0).y + bands.get(0).height);
            return gap >= medianH * 0.55 && twoRowTableScore(gridRows) >= 4;
        }
        if (bands.size() < 3) {
            return false;
        }
        int wideGaps = 0;
        for (int i = 1; i < bands.size(); i++) {
            Rectangle prev = bands.get(i - 1);
            Rectangle cur = bands.get(i);
            int gap = cur.y - (prev.y + prev.height);
            if (gap >= medianH * 0.55) {
                wideGaps++;
            }
        }
        return (double) wideGaps / (bands.size() - 1) >= 0.6;
    }

    /**
     * 2 行表格相似度：表头短标签 +1、行为 2 列 +1、全部单元格 ≤20 字符 +2、
     * 存在数值/货币/日期 +1。出现长句或句末标点直接判为非表格。
     */
    private int twoRowTableScore(List<List<OcrLine>> rows) {
        int score = 0;
        boolean numeric = false;
        boolean allShort = true;
        for (List<OcrLine> row : rows) {
            if (row.size() == 2) {
                score++;
            }
            for (OcrLine cell : row) {
                String text = cell.getText() == null ? "" : cell.getText().trim();
                if (text.isEmpty()) {
                    continue;
                }
                if (text.length() > 32 || endsWithSentencePunctuation(text)) {
                    return -1;
                }
                if (text.length() > 20) {
                    allShort = false;
                }
                if (looksLikeValue(text)) {
                    numeric = true;
                }
            }
        }
        if (allShort) {
            score += 2;
        }
        if (numeric) {
            score++;
        }
        boolean headerLike = rows.get(0).stream()
                .allMatch(cell -> cell.getText() != null && cell.getText().trim().length() <= 14);
        if (headerLike) {
            score++;
        }
        return numeric || headerLike ? score : -1;
    }

    private boolean endsWithSentencePunctuation(String text) {
        char last = text.charAt(text.length() - 1);
        return last == '.' || last == '!' || last == '?' || last == ';' || last == '。'
                || last == '！' || last == '？' || last == '；';
    }

    /** 数值/货币/日期/百分比：表格数据列的典型形态。 */
    private boolean looksLikeValue(String text) {
        return text.matches("^[¥$€£]?[0-9][0-9.,%/\\-:]*$")
                || text.matches("^[0-9]{4}[-/][0-9]{1,2}([-/][0-9]{1,2})?$")
                || text.matches("^[A-Za-z]{1,4}[-_]?[0-9]{2,}.*$");
    }

    /** 行聚类：垂直中心差在一个行高内视为同一行。 */
    private List<List<OcrLine>> clusterRows(List<OcrLine> lines, double medianH) {
        List<List<OcrLine>> rows = new ArrayList<>();
        for (OcrLine line : lines) {
            List<OcrLine> last = rows.isEmpty() ? null : rows.get(rows.size() - 1);
            double center = line.getBounds().getCenterY();
            double lastCenter = last == null ? 0
                    : last.get(last.size() - 1).getBounds().getCenterY();
            if (last != null && Math.abs(center - lastCenter) <= medianH * 0.6) {
                last.add(line);
            } else {
                List<OcrLine> created = new ArrayList<>();
                created.add(line);
                rows.add(created);
            }
        }
        return rows;
    }

    /** 同一行内的单元格应有水平间隙，否则只是被拆碎的一行正文。 */
    private boolean hasColumnGap(List<OcrLine> cells, double medianH) {
        for (int i = 1; i < cells.size(); i++) {
            Rectangle prev = cells.get(i - 1).getBounds();
            Rectangle cur = cells.get(i).getBounds();
            if (cur.x - (prev.x + prev.width) >= medianH * 0.35) {
                return true;
            }
        }
        return false;
    }

    /** 把各候选行单元格的左缘聚成列起点。 */
    private List<Integer> clusterX(List<List<OcrLine>> candidates, double medianH) {
        List<Integer> xs = new ArrayList<>();
        for (List<OcrLine> row : candidates) {
            for (OcrLine cell : row) {
                xs.add(cell.getBounds().x);
            }
        }
        xs.sort(Integer::compareTo);
        double tolerance = Math.max(6, medianH * 0.5);
        List<Integer> starts = new ArrayList<>();
        int sum = xs.get(0);
        int count = 1;
        for (int i = 1; i < xs.size(); i++) {
            if (xs.get(i) - sum / (double) count <= tolerance) {
                sum += xs.get(i);
                count++;
            } else {
                starts.add(sum / count);
                sum = xs.get(i);
                count = 1;
            }
        }
        starts.add(sum / count);
        return starts;
    }

    private int columnOf(Rectangle box, List<int[]> columns) {
        double center = box.getCenterX();
        for (int i = 0; i < columns.size(); i++) {
            int[] range = columns.get(i);
            if (center >= range[0] && center < range[1]) {
                return i;
            }
        }
        return -1;
    }

    /** 给表格内的行写入单元格标注。 */
    private List<OcrLine> markTableCells(List<OcrLine> lines, List<TableGrid> tables) {
        if (tables.isEmpty()) {
            return lines;
        }
        List<OcrLine> out = new ArrayList<>(lines.size());
        for (OcrLine line : lines) {
            LineStructure structure = line.getStructure();
            boolean marked = false;
            for (TableGrid table : tables) {
                if (!table.contains(line.getBounds())) {
                    continue;
                }
                int row = table.rowOf(line.getBounds());
                int col = table.columnOf(line.getBounds());
                if (row >= 0 && col >= 0) {
                    structure = structure.withCell(table.id(), row, col, table.bounds());
                    marked = true;
                    break;
                }
            }
            out.add(marked ? line.withStructure(structure) : line);
        }
        return out;
    }

    // ==================== 段落 ====================

    /** 把连续齐头、等宽、紧邻的非表格行标成一个段落（保留逐行换行）。 */
    private List<OcrLine> markParagraphs(List<OcrLine> lines, List<TableGrid> tables,
                                         double globalMedianHeight) {
        List<OcrLine> byPosition = new ArrayList<>(lines);
        byPosition.sort(Comparator
                .comparingInt((OcrLine line) -> line.getBounds().y)
                .thenComparingInt(line -> line.getBounds().x));
        List<List<OcrLine>> groups = new ArrayList<>();
        List<OcrLine> current = new ArrayList<>();
        for (OcrLine line : byPosition) {
            if (line.getStructure().inTable()) {
                flush(current, groups);
                continue;
            }
            if (!current.isEmpty() && !sameParagraph(current, line)) {
                flush(current, groups);
            }
            current.add(line);
        }
        flush(current, groups);

        List<OcrLine> out = new ArrayList<>(lines);
        int paragraphId = 0;
        for (List<OcrLine> group : groups) {
            if (group.size() < paragraphMinLines) {
                continue;
            }
            Rectangle bounds = union(group);
            LineStructure.Alignment alignment = alignmentOf(group, bounds);
            if (!paragraphIncludeTitles) {
                // 大标题行高通常是正文的 2 倍以上：不判为段落，仍按第二批合并送翻译
                double avgHeight = group.stream().mapToDouble(line -> line.getBounds().height)
                        .average().orElse(0);
                if (avgHeight > globalMedianHeight * 1.6) {
                    continue;
                }
                // 居中的多行大标题不是段落：仍按第二批行为合并成一个语义单元送翻译
                if (alignment == LineStructure.Alignment.CENTER
                        || alignment == LineStructure.Alignment.RIGHT) {
                    continue;
                }
            }
            for (int i = 0; i < group.size(); i++) {
                OcrLine line = group.get(i);
                LineStructure structure = line.getStructure()
                        .withParagraph(paragraphId, i, bounds)
                        .withAlignment(alignment);
                replace(out, line, line.withStructure(structure));
            }
            paragraphId++;
        }
        return out;
    }

    /** 按对象身份替换列表中的行（同一对象可能被多次引用，只替换第一次）。 */
    private void replace(List<OcrLine> target, OcrLine from, OcrLine to) {
        for (int i = 0; i < target.size(); i++) {
            if (target.get(i) == from) {
                target.set(i, to);
                return;
            }
        }
    }

    private void flush(List<OcrLine> current, List<List<OcrLine>> groups) {
        if (!current.isEmpty()) {
            groups.add(new ArrayList<>(current));
            current.clear();
        }
    }

    /** 相邻两行是否属于同一段落（首行允许缩进，后续行必须齐头）。 */
    private boolean sameParagraph(List<OcrLine> group, OcrLine next) {
        Rectangle a = group.get(group.size() - 1).getBounds();
        Rectangle b = next.getBounds();
        double minH = Math.min(a.height, b.height);
        double maxH = Math.max(a.height, b.height);
        if (Math.abs(a.height - b.height) > maxH * 0.35) {
            return false;
        }
        double vGap = Math.max(0, Math.max(b.y - (a.y + a.height), a.y - (b.y + b.height)));
        if (vGap > minH * 0.75) {
            return false;
        }
        int left = Math.max(a.x, b.x);
        int right = Math.min(a.x + a.width, b.x + b.width);
        if (right - left < Math.min(a.width, b.width) * 0.6) {
            return false;
        }
        double leftDiff = Math.abs(a.x - b.x);
        return group.size() == 1
                ? leftDiff <= minH * 1.5     // 首行缩进（中文常见 2 字符）
                : leftDiff <= minH * 0.6;    // 后续行齐头
    }

    /** 用左/右/中心缘的一致性推断段落对齐方式。 */
    private LineStructure.Alignment alignmentOf(List<OcrLine> group, Rectangle bounds) {
        int leftHits = 0;
        int rightHits = 0;
        int centerHits = 0;
        int tolerance = Math.max(4, (int) (bounds.width * 0.06));
        for (OcrLine line : group) {
            Rectangle box = line.getBounds();
            if (Math.abs(box.x - bounds.x) <= tolerance) {
                leftHits++;
            }
            if (Math.abs((box.x + box.width) - (bounds.x + bounds.width)) <= tolerance) {
                rightHits++;
            }
            if (Math.abs(box.getCenterX() - bounds.getCenterX()) <= tolerance) {
                centerHits++;
            }
        }
        double ratio = 0.55;
        boolean left = leftHits >= group.size() * ratio;
        boolean right = rightHits >= group.size() * ratio;
        boolean center = centerHits >= group.size() * ratio;
        if (left && right) {
            return LineStructure.Alignment.JUSTIFY;
        }
        if (right) {
            return LineStructure.Alignment.RIGHT;
        }
        if (center && !left) {
            return LineStructure.Alignment.CENTER;
        }
        return LineStructure.Alignment.LEFT;
    }

    // ==================== 工具 ====================

    private double medianHeight(List<OcrLine> lines) {
        List<Integer> heights = new ArrayList<>(lines.size());
        for (OcrLine line : lines) {
            heights.add(line.getBounds().height);
        }
        heights.sort(Integer::compareTo);
        return heights.get(heights.size() / 2);
    }

    private Rectangle union(List<OcrLine> lines) {
        Rectangle out = lines.get(0).getBounds();
        for (int i = 1; i < lines.size(); i++) {
            out = out.union(lines.get(i).getBounds());
        }
        return out;
    }
}
