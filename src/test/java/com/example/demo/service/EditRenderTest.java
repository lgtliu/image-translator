package com.example.demo.service;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.LayoutProperties;
import com.example.demo.config.RefineProperties;
import com.example.demo.edit.EditableBlock;
import com.example.demo.edit.EditRenderService;
import com.example.demo.inpaint.InpaintGate;
import com.example.demo.inpaint.RefinedEraser;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.LayoutPlanner;
import com.example.demo.layout.ScriptDetector;
import com.example.demo.layout.TextBlockBuilder;
import com.example.demo.layout.TextPainter;
import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 译文可编辑（底图 + 文本块重绘）的回归测试。
 *
 * <p>三条约束：</p>
 * <ol>
 *   <li>首次渲染必须同时产出「擦除后未写字的底图」与文本块，底图上不能残留原文；</li>
 *   <li>拿同一批块在底图上重绘，结果要与首次输出一致（改一个词不应让别的块漂移）；</li>
 *   <li>改译文或改字号必须真的改变输出，且实际字号回写到块里。</li>
 * </ol>
 */
class EditRenderTest {

    @Test
    @DisplayName("首次渲染产出底图与文本块，底图上不残留原文")
    void firstPassExposesBaseAndBlocks() {
        Rectangle box = new Rectangle(20, 20, 240, 40);
        BufferedImage source = whiteWithText("Hello", box);
        ImageRenderService service = renderService();

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");

        assertFalse(outcome.blocks().isEmpty(), "没有产出可编辑文本块");
        EditableBlock block = outcome.blocks().get(0);
        assertEquals(box.x, block.x());
        assertEquals(box.y, block.y());
        assertEquals("你好", block.text());
        assertTrue(block.fontSize() > 0, "实际字号没有回写");

        // 底图是擦除后、未写字的版本：框内应为干净背景
        assertTrue(darkPixels(outcome.base(), box) < 6,
                "底图仍残留原文笔画，说明底图不是擦除后的状态");
        // 成图上要有字
        assertTrue(darkPixels(outcome.image(), box) > 6, "成图没有绘制译文");
    }

    @Test
    @DisplayName("同一批块在底图上重绘，结果与首次输出一致")
    void rerenderWithSameBlocksReproducesFirstPass() {
        Rectangle first = new Rectangle(20, 20, 240, 40);
        Rectangle second = new Rectangle(20, 60, 240, 36);
        List<OcrLine> lines = List.of(line("Hello", first), line("World", second));
        BufferedImage source = white(320, 120);
        ImageRenderService service = renderService();
        EditRenderService editService = new EditRenderService(layoutEngine(), service);

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, lines, List.of("你好世界", "第二行"), "zh-CN");
        EditRenderService.Result rerender =
                editService.render(outcome.base(), outcome.blocks(), "zh-CN");

        int firstPassInk = darkPixels(outcome.image(), new Rectangle(0, 0, 320, 120));
        int secondPassInk = darkPixels(rerender.image(), new Rectangle(0, 0, 320, 120));
        assertTrue(firstPassInk > 10, "首次渲染没画出字，测试前提不成立");
        assertTrue(Math.abs(firstPassInk - secondPassInk) <= Math.max(4, firstPassInk / 8),
                "重绘与首次输出差异过大：首次 " + firstPassInk + " 像素，重绘 " + secondPassInk);
    }

    @Test
    @DisplayName("改译文后重绘，对应区域笔画随之变化")
    void editingTextChangesPixels() {
        Rectangle box = new Rectangle(20, 20, 240, 40);
        BufferedImage source = whiteWithText("Hello", box);
        ImageRenderService service = renderService();
        EditRenderService editService = new EditRenderService(layoutEngine(), service);

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");
        List<EditableBlock> edited = new ArrayList<>(outcome.blocks());
        EditableBlock original = edited.get(0);
        edited.set(0, original.patch("全新的译文内容", null, null));

        EditRenderService.Result result = editService.render(outcome.base(), edited, "zh-CN");

        assertTrue(darkPixels(result.image(), box) > 6, "改词后没有画出来");
        assertTrue(pixelDiff(result.image(), outcome.image(), box) > 20,
                "改词后像素没有变化，说明仍画的是旧译文");
        assertEquals("全新的译文内容", result.blocks().get(0).text());
    }

    @Test
    @DisplayName("改字号：调小后按新字号绘制，实际字号回写")
    void editingFontSizeApplies() {
        Rectangle box = new Rectangle(20, 20, 240, 40);
        BufferedImage source = whiteWithText("Hello", box);
        ImageRenderService service = renderService();
        EditRenderService editService = new EditRenderService(layoutEngine(), service);

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");
        EditableBlock block = outcome.blocks().get(0);
        assertTrue(block.fontSize() > 12, "首次字号应接近框高，测试前提不成立");

        List<EditableBlock> edited = new ArrayList<>(outcome.blocks());
        edited.set(0, block.patch(null, 10f, null));
        EditRenderService.Result result = editService.render(outcome.base(), edited, "zh-CN");

        assertEquals(10f, result.blocks().get(0).fontSize(), 0.6f,
                "实际字号没有按用户设定回写");
        assertTrue(darkPixels(result.image(), box) < darkPixels(outcome.image(), box),
                "字号调小后笔画数量没有减少");
    }

    @Test
    @DisplayName("隐藏某块后重绘，该区域留白")
    void hidingBlockLeavesBlank() {
        Rectangle box = new Rectangle(20, 20, 240, 40);
        BufferedImage source = whiteWithText("Hello", box);
        ImageRenderService service = renderService();
        EditRenderService editService = new EditRenderService(layoutEngine(), service);

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");
        List<EditableBlock> edited = new ArrayList<>(outcome.blocks());
        edited.set(0, edited.get(0).patch(null, null, false));

        EditRenderService.Result result = editService.render(outcome.base(), edited, "zh-CN");
        assertTrue(darkPixels(result.image(), box) < 6, "隐藏后框内仍有笔画");
    }

    @Test
    @DisplayName("拖拽移动：文字画在新位置，旧位置干净，越界坐标被钳制回图内")
    void movingBlockChangesPosition() {
        Rectangle box = new Rectangle(20, 20, 240, 40);
        BufferedImage source = whiteWithText("Hello", box);
        ImageRenderService service = renderService();
        EditRenderService editService = new EditRenderService(layoutEngine(), service);

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");
        EditableBlock block = outcome.blocks().get(0);

        // 合法移动：(20,20) -> (60,60)
        EditableBlock moved = block.patch(null, null, null, 60, 60).clampedTo(320, 120);
        assertEquals(60, moved.x(), "移动后的横坐标不对");
        assertEquals(60, moved.y(), "移动后的纵坐标不对");
        EditRenderService.Result result = editService.render(outcome.base(), List.of(moved), "zh-CN");
        assertEquals(60, result.blocks().get(0).x(), "重绘结果没有保留新坐标");
        assertTrue(darkPixels(result.image(), new Rectangle(60, 60, 240, 40)) > 6,
                "移动后新位置没有画出文字");
        assertTrue(darkPixels(result.image(), box) < 6, "旧位置仍残留文字");

        // 越界钳制：拖到 (5000,5000) 应被拉回图内，而不是整块丢失
        EditableBlock out = block.patch(null, null, null, 5000, 5000).clampedTo(320, 120);
        EditRenderService.Result outResult = editService.render(outcome.base(), List.of(out), "zh-CN");
        assertTrue(outResult.blocks().get(0).x() >= 0 && outResult.blocks().get(0).x() < 320,
                "越界坐标没有被钳制回图内");
        assertTrue(darkPixels(outResult.image(), new Rectangle(0, 0, 320, 120)) > 6,
                "钳制后的块没有被绘制");
    }

    @Test
    @DisplayName("补丁可改颜色与对齐：字段回写生效，非法对齐保持原值")
    void patchColorAndAlign() {
        Rectangle box = new Rectangle(20, 20, 240, 40);
        BufferedImage source = whiteWithText("Hello", box);
        ImageRenderService service = renderService();

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");
        EditableBlock block = outcome.blocks().get(0);

        EditableBlock patched = block.patch(null, null, null, null, null, 0xFF0000, "CENTER");
        assertEquals(0xFF0000, patched.colorRgb(), "颜色补丁没有生效");
        assertEquals("CENTER", patched.align(), "对齐补丁没有生效");
        assertEquals(block.x(), patched.x(), "未提交的坐标不应变化");

        EditableBlock badAlign = block.patch(null, null, null, null, null, null, "not-an-align");
        assertEquals(block.align(), badAlign.align(), "非法对齐值应保持原值");

        EditRenderService editService = new EditRenderService(layoutEngine(), service);
        EditRenderService.Result result = editService.render(outcome.base(), List.of(patched), "zh-CN");
        assertEquals("CENTER", result.blocks().get(0).align(), "重绘结果没有保留新对齐");
        // 红字在白底上不算「暗像素」，改判非白像素
        assertTrue(nonWhitePixels(result.image(), box) > 6, "改色后重绘没有画出文字");
        // 新颜色确实被用上了：框内应出现明显偏红的像素
        assertTrue(redPixels(result.image(), box) > 6, "重绘没有使用补丁指定的颜色");
    }

    @Test
    @DisplayName("缩放补丁：宽高与字号一起生效，中心保持不动")
    void resizePatchScalesAroundCenter() {
        // 用大图：放大一倍后框仍在图内，验证中心不因钳制漂移
        Rectangle box = new Rectangle(200, 100, 240, 40);
        BufferedImage source = whiteWithText("Hello", box, 640, 240);
        ImageRenderService service = renderService();
        EditRenderService editService = new EditRenderService(layoutEngine(), service);

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");
        EditableBlock block = outcome.blocks().get(0);
        int cx0 = block.x() + block.width() / 2;
        int cy0 = block.y() + block.height() / 2;

        // 与前端一致：缩放时由前端算好新 x/y 保持中心，宽高字号同步翻倍
        int nw = block.width() * 2, nh = block.height() * 2;
        EditableBlock bigger = block.patch(null, block.fontSize() * 2, null,
                cx0 - nw / 2, cy0 - nh / 2, nw, nh, null, null, null).clampedTo(640, 240);
        assertEquals(nw, bigger.width(), "宽度补丁没有生效");
        assertEquals(nh, bigger.height(), "高度补丁没有生效");
        assertEquals(cx0, bigger.x() + bigger.width() / 2, "缩放后中心横坐标漂移");
        assertEquals(cy0, bigger.y() + bigger.height() / 2, "缩放后中心纵坐标漂移");

        EditRenderService.Result result = editService.render(outcome.base(), List.of(bigger), "zh-CN");
        assertTrue(nonWhitePixels(result.image(), new Rectangle(0, 0, 640, 240)) > 6,
                "放大后没有绘制文字");
        assertTrue(result.blocks().get(0).fontSize() > block.fontSize(),
                "放大后实际字号没有变大");
    }

    @Test
    @DisplayName("旋转补丁：角度归一化并保留，重绘按旋转绘制")
    void rotatePatchAppliesRotation() {
        Rectangle box = new Rectangle(20, 20, 240, 40);
        BufferedImage source = whiteWithText("Hello", box);
        ImageRenderService service = renderService();
        EditRenderService editService = new EditRenderService(layoutEngine(), service);

        ImageRenderService.EditableOutcome outcome =
                service.renderEditable(source, List.of(line("Hello", box)), List.of("你好"), "zh-CN");
        EditableBlock block = outcome.blocks().get(0);

        // 30 度直接生效；等价的 390 度应归一化为 30 度
        EditableBlock tilted = block.patch(null, null, null, null, null,
                null, null, null, null, 30f);
        assertEquals(30f, tilted.rotation(), 0.01f, "旋转补丁没有生效");
        EditableBlock wrapped = block.patch(null, null, null, null, null,
                null, null, null, null, 390f);
        assertEquals(30f, wrapped.rotation(), 0.01f, "等价角度没有归一化");

        // 旋转 30 度后的绘制必须与不旋转明显不同（字形整体倾斜）
        EditRenderService.Result straight = editService.render(outcome.base(), List.of(block), "zh-CN");
        EditRenderService.Result result = editService.render(outcome.base(), List.of(tilted), "zh-CN");
        assertEquals(30f, result.blocks().get(0).rotation(), 0.01f, "重绘结果没有保留旋转角度");
        assertTrue(pixelDiff(result.image(), straight.image(), box) > 20,
                "旋转 30 度后绘制没有变化，说明旋转没有生效");
        assertTrue(nonWhitePixels(result.image(), new Rectangle(0, 0, 320, 120)) > 6,
                "旋转后整图没有绘制文字");
    }

    // ---------- 辅助 ----------

    private OcrLine line(String text, Rectangle box) {
        return new OcrLine(text, box, List.of(box), 0.9f);
    }

    private BufferedImage white(int width, int height) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        return image;
    }

    /** 白底 + 框内一段近黑原文，模拟真实图片（默认 320×120）。 */
    private BufferedImage whiteWithText(String text, Rectangle box) {
        return whiteWithText(text, box, 320, 120);
    }

    /** 白底 + 框内一段近黑原文，画布尺寸可指定（缩放/旋转用大图测试）。 */
    private BufferedImage whiteWithText(String text, Rectangle box, int width, int height) {
        BufferedImage image = white(width, height);
        Graphics2D g = image.createGraphics();
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING,
                    java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Font font = new Font("Arial", Font.BOLD, Math.max(10, box.height - 8));
            g.setFont(font);
            g.setColor(new Color(20, 20, 20));
            FontMetrics fm = g.getFontMetrics();
            g.drawString(text, box.x + 4, box.y + fm.getAscent() + 2);
        } finally {
            g.dispose();
        }
        return image;
    }

    private int darkPixels(BufferedImage image, Rectangle area) {
        int count = 0;
        for (int y = Math.max(0, area.y); y < Math.min(image.getHeight(), area.y + area.height); y++) {
            for (int x = Math.max(0, area.x); x < Math.min(image.getWidth(), area.x + area.width); x++) {
                int rgb = image.getRGB(x, y) & 0xFFFFFF;
                int gray = ((rgb >> 16) & 0xFF) + ((rgb >> 8) & 0xFF) + (rgb & 0xFF);
                if (gray < 200) {
                    count++;
                }
            }
        }
        return count;
    }

    /** 非白像素数（抗锯齿边缘也计入），用于彩色文字的存在性判断。 */
    private int nonWhitePixels(BufferedImage image, Rectangle area) {
        int count = 0;
        for (int y = Math.max(0, area.y); y < Math.min(image.getHeight(), area.y + area.height); y++) {
            for (int x = Math.max(0, area.x); x < Math.min(image.getWidth(), area.x + area.width); x++) {
                if ((image.getRGB(x, y) & 0xFFFFFF) != 0xFFFFFF) {
                    count++;
                }
            }
        }
        return count;
    }

    /** 偏红像素数（R 明显高于 G/B），用于验证补丁颜色真的被用上。 */
    private int redPixels(BufferedImage image, Rectangle area) {
        int count = 0;
        for (int y = Math.max(0, area.y); y < Math.min(image.getHeight(), area.y + area.height); y++) {
            for (int x = Math.max(0, area.x); x < Math.min(image.getWidth(), area.x + area.width); x++) {
                int rgb = image.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (r > 140 && r > g + 60 && r > b + 60) {
                    count++;
                }
            }
        }
        return count;
    }

    private int pixelDiff(BufferedImage a, BufferedImage b, Rectangle area) {
        int count = 0;
        for (int y = Math.max(0, area.y); y < Math.min(a.getHeight(), area.y + area.height); y++) {
            for (int x = Math.max(0, area.x); x < Math.min(a.getWidth(), area.x + area.width); x++) {
                if ((a.getRGB(x, y) & 0xFFFFFF) != (b.getRGB(x, y) & 0xFFFFFF)) {
                    count++;
                }
            }
        }
        return count;
    }

    /** layout.v2 开启的版面引擎（与生产默认一致）。 */
    private LayoutEngine layoutEngine() {
        LayoutProperties layout = new LayoutProperties();
        layout.setV2(true);
        return new LayoutEngine(new TextBlockBuilder(new ScriptDetector()),
                new LayoutPlanner(), new TextPainter(), layout);
    }

    /** 渲染服务：LaMa 未加载时自动走色块擦除，测试不依赖 197MB 模型。 */
    private ImageRenderService renderService() {
        LamaProperties lamaProps = new LamaProperties();
        LamaInpaintService lama = new LamaInpaintService(lamaProps);
        InpaintQualityAuditor auditor = new InpaintQualityAuditor();
        RefineProperties refineProps = new RefineProperties();
        refineProps.setEnabled(false);
        RefinedEraser refinedEraser = new RefinedEraser(lama, refineProps);
        InpaintGate gate = new InpaintGate(lama, refinedEraser, refineProps, auditor, lamaProps);
        LayoutProperties layout = new LayoutProperties();
        layout.setV2(true);
        LayoutEngine engine = new LayoutEngine(new TextBlockBuilder(new ScriptDetector()),
                new LayoutPlanner(), new TextPainter(), layout);
        return new ImageRenderService(lama, auditor, gate, lamaProps, engine, layout,
                refinedEraser, refineProps, new ImageDamageDetector());
    }
}
