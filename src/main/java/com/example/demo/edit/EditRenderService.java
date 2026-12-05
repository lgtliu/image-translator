package com.example.demo.edit;

import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.TextSlot;
import com.example.demo.model.LineStructure;
import com.example.demo.service.ImageRenderService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

/**
 * 可编辑重绘服务：在「擦除后的底图」上按文本块重新绘制译文。
 *
 * <p>与首次渲染的区别只有一个：块的坐标、字号、颜色来自 {@link EditableBlock}
 * 而不是现场推算。排版规则仍然是同一套 {@link TextSlot} + {@code TextPainter}
 * （框内裁剪、自动折行、放不下则缩字号、下限仍放不下用省略号），
 * 因此「底图 + 全部块」重画出来的图与首次输出一致，用户只改一个词时其它块不会漂移。</p>
 *
 * <p>每次重绘都从底图重新开始，不在上一版结果上叠加——反复编辑不会让笔画越描越黑。</p>
 */
@Service
public class EditRenderService {

    private static final Logger log = LoggerFactory.getLogger(EditRenderService.class);

    /** 版面引擎：提供与首次渲染相同的槽位绘制（{@code TextPainter}）。 */
    private final LayoutEngine layoutEngine;

    /** 渲染服务：复用其字体选择，保证中英文与首次输出同一字体。 */
    private final ImageRenderService renderService;

    public EditRenderService(LayoutEngine layoutEngine, ImageRenderService renderService) {
        this.layoutEngine = layoutEngine;
        this.renderService = renderService;
    }

    /**
     * 重绘结果。
     *
     * @param image  绘制后的图片（底图副本，不修改传入的底图对象）
     * @param blocks 回写了实际字号的块列表，供前端更新输入框
     */
    public record Result(BufferedImage image, List<EditableBlock> blocks) {
    }

    /**
     * 在底图上重绘全部块。
     *
     * @param baseImage  擦除后的底图（不修改）
     * @param blocks     文本块；text 为空或 visible=false 的块跳过（对应区域保持空白）
     * @param targetLang 目标语言，决定字体
     * @return 重绘图与回写字号后的块
     */
    public Result render(BufferedImage baseImage, List<EditableBlock> blocks, String targetLang) {
        BufferedImage canvas = new BufferedImage(baseImage.getWidth(), baseImage.getHeight(),
                BufferedImage.TYPE_INT_RGB);
        Graphics2D copy = canvas.createGraphics();
        try {
            copy.drawImage(baseImage, 0, 0, null);
        } finally {
            copy.dispose();
        }

        List<EditableBlock> updated = new ArrayList<>(blocks.size());
        Graphics2D g = canvas.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Font baseFont = renderService.fontFor(targetLang);
            Rectangle imageBounds = new Rectangle(0, 0, canvas.getWidth(), canvas.getHeight());

            for (EditableBlock block : blocks) {
                if (!block.drawable()) {
                    updated.add(block);
                    continue;
                }
                // 旋转块绕自身中心转动画布：框已由控制器钳制在图内，不再做轴对齐裁剪，
                // 否则 intersection 会把旋转后的可视范围错误地缩小
                float rot = block.rotation();
                boolean rotated = Math.abs(rot) > 0.05f;
                Rectangle box = rotated
                        ? block.bounds()
                        : block.bounds().intersection(imageBounds);
                if (box.width < 4 || box.height < 4) {
                    updated.add(block);
                    continue;
                }
                float cap = Math.max(1f, block.fontSize());
                float min = Math.min(Math.max(1f, block.minFont()), cap);
                TextSlot slot = new TextSlot(box, cap, min, Math.max(1, block.maxLines()),
                        alignmentOf(block.align()), rot);
                if (rotated) {
                    // P1-2：与首轮渲染一致，旋转后用宽高互换的本地框绘制，
                    // 否则竖排标签可用宽度仍是原框窄边，FRONT/DETAIL 会被压到极小。
                    slot = slot.withBounds(slot.paintBounds());
                    g.rotate(Math.toRadians(rot), box.getCenterX(), box.getCenterY());
                }
                float actual;
                try {
                    actual = layoutEngine.paint(g, block.text(), slot,
                            new Color(block.colorRgb() & 0xFFFFFF), baseFont);
                } finally {
                    if (rotated) {
                        g.rotate(-Math.toRadians(rot), box.getCenterX(), box.getCenterY());
                    }
                }
                updated.add(block.withRenderedFontSize(actual));
            }
        } finally {
            g.dispose();
        }
        log.info("可编辑重绘完成：{} 块，其中 {} 块实际绘制", blocks.size(),
                updated.stream().filter(EditableBlock::drawable).count());
        return new Result(canvas, updated);
    }

    /** 对齐方式字符串转枚举；非法值退回左对齐，不让脏数据把绘制打断。 */
    private LineStructure.Alignment alignmentOf(String align) {
        try {
            return LineStructure.Alignment.valueOf(align == null ? "LEFT" : align.toUpperCase());
        } catch (IllegalArgumentException e) {
            return LineStructure.Alignment.LEFT;
        }
    }
}
