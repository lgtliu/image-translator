package com.example.demo.layout;

import com.example.demo.model.OcrLine;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 阅读顺序排序（第二批排版优化）。
 *
 * <p>旧实现只按「先上后下、先左后右」排序，遇到双栏/多栏版面会把左右两栏
 * 按行交错读出（左栏第 1 行、右栏第 1 行、左栏第 2 行……），翻译上下文和
 * 块分组都会跟着错。本类在保留行序（表格、表单靠它）的前提下，识别出
 * 「贯穿整幅内容的空白栏缝」后按栏优先排序。</p>
 *
 * <p>分栏判据（缺一不可，避免把表单一类的行式版面误判成两栏）：</p>
 * <ol>
 *   <li>栏缝处没有任何文本行覆盖，且宽度不小于 0.8 倍行高中位数；</li>
 *   <li>栏缝落在内容区 15%~85% 之间，且能切出 2~4 栏；</li>
 *   <li>每栏至少 2 行，各栏宽度相差不超过 2.2 倍；</li>
 *   <li>各栏右缘对齐（居中排版的栏不满足，判决回归行序）——双栏正文是
 *       两端对齐的，表单里「标签列」的右缘是参差的。</li>
 * </ol>
 */
public final class ReadingOrder {

    /** 排序模式。 */
    public enum Mode {
        /** 一律按行排序（旧行为）。 */
        ROWS,
        /** 强制按检测到的栏排序。 */
        COLUMNS,
        /** 自动：分栏判据全部满足才按栏排序，否则按行。 */
        AUTO;

        /**
         * 解析配置值，非法值按 {@link #ROWS} 处理。
         *
         * @param value 配置字符串（rows / columns / auto，大小写不敏感）
         * @return 排序模式
         */
        public static Mode parse(String value) {
            if (value == null || value.isBlank()) {
                return ROWS;
            }
            return switch (value.trim().toLowerCase()) {
                case "columns", "column" -> COLUMNS;
                case "auto" -> AUTO;
                default -> ROWS;
            };
        }
    }

    private ReadingOrder() {
    }

    /**
     * 按指定模式排序（返回新列表，不改动入参）。
     *
     * @param lines 待排序的行
     * @param mode  排序模式
     * @return 按阅读顺序排列的行
     */
    public static List<OcrLine> sort(List<OcrLine> lines, Mode mode) {
        return sort(lines, mode, List.of());
    }

    /**
     * 按指定模式排序，并把表格区域排除在分栏检测之外（表格必须按行读）。
     *
     * @param lines  待排序的行
     * @param mode   排序模式
     * @param tables 已识别的表格网格，可为空
     * @return 按阅读顺序排列的行
     */
    public static List<OcrLine> sort(List<OcrLine> lines, Mode mode, List<TableGrid> tables) {
        List<OcrLine> sorted = new ArrayList<>(lines == null ? List.of() : lines);
        if (sorted.size() < 2 || mode == Mode.ROWS) {
            sortRows(sorted);
            return sorted;
        }
        List<TableGrid> grids = tables == null ? List.of() : tables;
        int tableLines = 0;
        for (OcrLine line : sorted) {
            if (inTable(line, grids)) {
                tableLines++;
            }
        }
        if (tableLines >= sorted.size() * 0.4) {
            // 表格为主的版面：跨列按栏读会打乱单元格与表头的对应关系
            sortRows(sorted);
            return sorted;
        }

        List<int[]> columns = detectColumns(sorted, mode == Mode.COLUMNS, grids);
        if (columns.isEmpty()) {
            sortRows(sorted);
            return sorted;
        }
        Rectangle content = union(sorted);
        List<OcrLine> top = new ArrayList<>();
        List<OcrLine> bottom = new ArrayList<>();
        List<OcrLine> rest = new ArrayList<>();
        for (OcrLine line : sorted) {
            if (!isSpanning(line.getBounds(), content)) {
                rest.add(line);
            } else if (line.getBounds().y <= content.y + content.height * 0.25) {
                top.add(line);
            } else if (line.getBounds().y >= content.y + content.height * 0.75) {
                bottom.add(line);
            } else {
                // 居中的通栏行无法可靠判断属于哪一栏，留在行序里按中心就近归属
                rest.add(line);
            }
        }
        top.sort(Comparator
                .comparingInt((OcrLine line) -> line.getBounds().y)
                .thenComparingInt(line -> line.getBounds().x));
        bottom.sort(Comparator
                .comparingInt((OcrLine line) -> line.getBounds().y)
                .thenComparingInt(line -> line.getBounds().x));
        rest.sort(Comparator
                .comparingInt((OcrLine line) -> columnOf(line.getBounds(), columns))
                .thenComparingInt(line -> line.getBounds().y)
                .thenComparingInt(line -> line.getBounds().x));
        List<OcrLine> ordered = new ArrayList<>(sorted.size());
        ordered.addAll(top);
        ordered.addAll(rest);
        ordered.addAll(bottom);
        return ordered;
    }

    /** 是否为跨越整幅内容区的标题/页脚行：它不该把栏缝「填满」。 */
    private static boolean isSpanning(Rectangle box, Rectangle content) {
        return box.width >= content.width * 0.72;
    }

    private static boolean inTable(OcrLine line, List<TableGrid> grids) {
        for (TableGrid grid : grids) {
            if (grid.contains(line.getBounds())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 行序：先按行带分组，再在带内从左到右。
     *
     * <p>不能直接按 y 再按 x 排：同一视觉行的两个标题框（如 THEM / YOU）y 常差几像素，
     * 旧写法会把右侧框排到前面。这里先把垂直中心相近的框归为同一行带。</p>
     */
    private static void sortRows(List<OcrLine> lines) {
        if (lines.size() < 2) {
            return;
        }
        double medianH = medianHeight(lines);
        List<List<OcrLine>> bands = new ArrayList<>();
        for (OcrLine line : new ArrayList<>(lines)) {
            List<OcrLine> last = bands.isEmpty() ? null : bands.get(bands.size() - 1);
            double center = line.getBounds().getCenterY();
            double lastCenter = last == null ? 0
                    : last.get(last.size() - 1).getBounds().getCenterY();
            if (last != null && Math.abs(center - lastCenter) <= medianH * 0.6) {
                last.add(line);
            } else {
                List<OcrLine> band = new ArrayList<>();
                band.add(line);
                bands.add(band);
            }
        }
        List<OcrLine> ordered = new ArrayList<>(lines.size());
        for (List<OcrLine> band : bands) {
            band.sort(Comparator.comparingInt((OcrLine line) -> line.getBounds().x));
            ordered.addAll(band);
        }
        lines.clear();
        lines.addAll(ordered);
    }

    /**
     * 检测竖向栏缝并切出各栏的横向范围。
     *
     * @param lines 文本行
     * @param force 强制模式（跳过右缘对齐等保守判据）
     * @return 各栏的 [left, right) 范围；不存在分栏时返回空列表
     */
    private static List<int[]> detectColumns(List<OcrLine> lines, boolean force,
                                             List<TableGrid> grids) {
        Rectangle content = union(lines);
        if (content.width < 40 || content.height < 40) {
            return List.of();
        }
        int width = content.width;
        double medianHeight = medianHeight(lines);
        int minGutter = (int) Math.max(6, Math.round(medianHeight * 0.8));

        // 逐像素统计横向占用；通栏标题与表格单元格不参与，否则栏缝会被填满
        boolean[] occupied = new boolean[width];
        for (OcrLine line : lines) {
            if (isSpanning(line.getBounds(), content) || inTable(line, grids)) {
                continue;
            }
            Rectangle box = line.getBounds();
            int from = Math.max(0, box.x - content.x);
            int to = Math.min(width, box.x + box.width - content.x);
            for (int x = from; x < to; x++) {
                occupied[x] = true;
            }
        }

        int guard = (int) Math.round(width * 0.15);
        List<Integer> gutters = new ArrayList<>();
        int runStart = -1;
        for (int x = guard; x < width - guard; x++) {
            if (!occupied[x]) {
                if (runStart < 0) {
                    runStart = x;
                }
            } else {
                if (runStart >= 0 && x - runStart >= minGutter) {
                    gutters.add((runStart + x - 1) / 2);
                }
                runStart = -1;
            }
        }
        if (runStart >= 0 && width - guard - runStart >= minGutter) {
            gutters.add((runStart + width - guard - 1) / 2);
        }
        if (gutters.isEmpty() || gutters.size() > 3) {
            return List.of();
        }

        List<int[]> ranges = new ArrayList<>();
        int startX = content.x;
        for (int gutter : gutters) {
            ranges.add(new int[]{startX, content.x + gutter});
            startX = content.x + gutter;
        }
        ranges.add(new int[]{startX, content.x + width});

        List<List<OcrLine>> groups = new ArrayList<>();
        for (int[] range : ranges) {
            List<OcrLine> group = new ArrayList<>();
            for (OcrLine line : lines) {
                if (isSpanning(line.getBounds(), content) || inTable(line, grids)) {
                    continue;
                }
                int center = line.getBounds().x + line.getBounds().width / 2;
                if (center >= range[0] && center < range[1]) {
                    group.add(line);
                }
            }
            groups.add(group);
        }
        while (groups.size() > 2 && groups.stream().anyMatch(List::isEmpty)) {
            int empty = -1;
            for (int i = 0; i < groups.size(); i++) {
                if (groups.get(i).isEmpty()) {
                    empty = i;
                    break;
                }
            }
            groups.remove(empty);
            ranges.remove(empty);
        }
        if (groups.size() < 2 || groups.size() > 4) {
            return List.of();
        }
        int minWidth = Integer.MAX_VALUE;
        int maxWidth = 0;
        for (int[] range : ranges) {
            minWidth = Math.min(minWidth, range[1] - range[0]);
            maxWidth = Math.max(maxWidth, range[1] - range[0]);
        }
        if (minWidth < medianHeight * 2 || maxWidth > minWidth * 2.2) {
            return List.of();
        }
        if (!force) {
            for (int i = 0; i < groups.size(); i++) {
                List<OcrLine> group = groups.get(i);
                if (group.size() < 2) {
                    return List.of();
                }
                int columnWidth = ranges.get(i)[1] - ranges.get(i)[0];
                if ((!rightEdgesAligned(group, columnWidth)
                        && !leftEdgesAligned(group, columnWidth))
                        || !spansMostHeight(group, content)) {
                    return List.of();
                }
            }
        } else {
            for (List<OcrLine> group : groups) {
                if (group.isEmpty()) {
                    return List.of();
                }
            }
        }
        return ranges;
    }

    /** 判定一栏的右缘是否对齐（两端对齐的正文满足，参差的表单标签列不满足）。 */
    private static boolean rightEdgesAligned(List<OcrLine> group, int columnWidth) {
        List<Integer> rights = new ArrayList<>(group.size());
        for (OcrLine line : group) {
            rights.add(line.getBounds().x + line.getBounds().width);
        }
        rights.sort(Integer::compareTo);
        int median = rights.get(rights.size() / 2);
        int tolerance = (int) Math.round(columnWidth * 0.12);
        int aligned = 0;
        for (int right : rights) {
            if (Math.abs(right - median) <= tolerance) {
                aligned++;
            }
        }
        return (double) aligned / rights.size() >= 0.55;
    }

    /** 判定一栏的左缘是否对齐（左对齐的正文同样可作为分栏依据）。 */
    private static boolean leftEdgesAligned(List<OcrLine> group, int columnWidth) {
        List<Integer> lefts = new ArrayList<>(group.size());
        for (OcrLine line : group) {
            lefts.add(line.getBounds().x);
        }
        lefts.sort(Integer::compareTo);
        int median = lefts.get(lefts.size() / 2);
        int tolerance = (int) Math.round(columnWidth * 0.12);
        int aligned = 0;
        for (int left : lefts) {
            if (Math.abs(left - median) <= tolerance) {
                aligned++;
            }
        }
        return (double) aligned / lefts.size() >= 0.55;
    }

    /** 判定一栏是否纵向铺开（分栏正文两栏都接近通栏高度；局部小段不满足）。 */
    private static boolean spansMostHeight(List<OcrLine> group, Rectangle content) {
        int top = Integer.MAX_VALUE;
        int bottom = Integer.MIN_VALUE;
        for (OcrLine line : group) {
            top = Math.min(top, line.getBounds().y);
            bottom = Math.max(bottom, line.getBounds().y + line.getBounds().height);
        }
        return (bottom - top) >= content.height * 0.5;
    }

    /** 行属于第几栏（按横向中心点落在哪一栏的范围）。 */
    private static int columnOf(Rectangle box, List<int[]> columns) {
        int center = box.x + box.width / 2;
        for (int i = 0; i < columns.size(); i++) {
            int[] range = columns.get(i);
            if (center >= range[0] && center < range[1]) {
                return i;
            }
        }
        // 越界（理论上不会发生）按最近的一栏处理
        int best = 0;
        int bestDistance = Integer.MAX_VALUE;
        for (int i = 0; i < columns.size(); i++) {
            int[] range = columns.get(i);
            int distance = center < range[0] ? range[0] - center : center - range[1];
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return best;
    }

    private static Rectangle union(List<OcrLine> lines) {
        Rectangle out = lines.get(0).getBounds();
        for (int i = 1; i < lines.size(); i++) {
            out = out.union(lines.get(i).getBounds());
        }
        return out;
    }

    private static double medianHeight(List<OcrLine> lines) {
        List<Integer> heights = new ArrayList<>(lines.size());
        for (OcrLine line : lines) {
            heights.add(line.getBounds().height);
        }
        heights.sort(Integer::compareTo);
        return heights.get(heights.size() / 2);
    }
}
