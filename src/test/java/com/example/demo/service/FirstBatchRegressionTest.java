package com.example.demo.service;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.model.OcrDetection;
import com.example.demo.model.OcrLine;
import com.example.demo.model.TranslateResponse;
import com.example.demo.model.TranslationOutcome;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 第一批修复的自动化回归用例（A5-3 回归用例固化）。
 *
 * <p>把测试报告中的证据样本与 R1M 幻觉案例固化为可重复执行的断言，覆盖三项门禁：</p>
 * <ol>
 *   <li><b>识别召回（A1-1）</b>：固定样本的已知文本块必须被识别出来；</li>
 *   <li><b>幻觉过滤（P0-02 / A5-2）</b>：主图-4 R1M 案例（x=790、y=1134、宽 196、高 83）
 *       经完整流程后不得回写；</li>
 *   <li><b>空格与标点还原（P1-01 / A1-3）</b>：Recognize 结果不得出现粘连与重复引号。</li>
 * </ol>
 *
 * <p>回归样本位于 {@code src/test/resources/regress/}，与测试报告使用的三张样本一致；
 * 运行方式：{@code .\mvnw.cmd test -Dtest=FirstBatchRegressionTest}。</p>
 */
class FirstBatchRegressionTest {

    /** 与 application.properties 对齐的 OCR 配置，保证回归口径与线上一致。 */
    private static PpOcrProperties properties;
    private static PpOcrService ocrService;

    @BeforeAll
    static void setUp() {
        properties = new PpOcrProperties();
        String smallDet = "models/ppocr-v6/small/det.onnx";
        if (new File(smallDet).isFile()) {
            properties.setDetModelPath(smallDet);
            properties.setRecModelPath("models/ppocr-v6/small/rec.onnx");
            properties.setRecCharDictPath("models/ppocr-v6/small/dict.txt");
        }
        properties.setDetLimitSideLen(960);
        properties.setDetLimitType("min");
        properties.setDetMaxSideLimit(4000);
        properties.setDetThresh(0.25f);
        properties.setDetBoxThresh(0.3f);
        properties.setDetUnclipRatio(1.5f);
        properties.setUpscaleScales("0.35,1.0,1.8");
        properties.setRecMinScore(0.35f);
        properties.setMergeLineGapRatio(0.3f);
        properties.setMergeVerticalCenterRatio(0.35f);
        properties.setMergeHeightDiffRatio(0.3f);
        properties.setMinBoxGradient(4.0);

        ocrService = new PpOcrService(properties, new OcrResultRefiner(properties,
                createLayoutEngine(), new com.example.demo.config.LayoutProperties()));
        ocrService.init();
        assumeTrue(ocrService.isAvailable(), "本地 PP-OCR 模型不可用，跳过回归");
    }

    @Test
    @DisplayName("A1-1 识别召回：商品图标题块必须识别出中文标题")
    void toyImageRecall() throws IOException {
        List<OcrLine> lines = recognize("regress/sample-a-toy.jpg");
        printLines("商品图", lines);
        assertTrue(lines.stream().anyMatch(l -> l.getText().contains("凌云飞剑")),
                "商品图未识别出「凌云飞剑」标题块");
        // 发光艺术字英文曾被误识别为 Mem OJSturt 并顶替正确结果，这里固化防止回归
        assertTrue(lines.stream().anyMatch(l -> l.getText().contains("New") && l.getText().contains("Start")),
                "商品图英文标题未正确识别：" + lines);
        assertFalse(lines.stream().anyMatch(l -> l.getText().contains("OJSturt")),
                "商品图仍存在 Mem OJSturt 误识别");
        assertNoGluedText(lines);
    }

    @Test
    @DisplayName("A1-1 识别召回：公益证书标题、正文与编号必须完整识别")
    void certificateRecall() throws IOException {
        List<OcrLine> lines = recognize("regress/sample-b-cert.jpg");
        printLines("公益证书", lines);
        assertTrue(lines.stream().anyMatch(l -> l.getText().contains("年度公益证书")),
                "公益证书未识别出「年度公益证书」");
        assertTrue(lines.stream().anyMatch(l -> l.getText().contains("云端织语")),
                "公益证书未识别出「云端织语」");
        assertTrue(lines.stream().anyMatch(l -> l.getText().contains("2025")),
                "公益证书未识别出年份 2025");
        assertNoGluedText(lines);
    }

    @Test
    @DisplayName("P0-02 R1M 幻觉案例：原文=译文的短串不得回写")
    void r1mMustNotBeRendered() throws IOException {
        Rectangle box = new Rectangle(790, 1134, 196, 83);
        BufferedImage source = noisyImage(1254, 1254, box);

        OcrService stubOcr = new OcrService() {
            @Override
            public List<OcrLine> recognize(BufferedImage image, String lang) {
                return List.of(new OcrLine("R1M", box, List.of(box), 0.92f));
            }

            @Override
            public OcrDetection detectLanguage(BufferedImage image) {
                return new OcrDetection("eng", recognize(image, "eng"));
            }

            @Override
            public List<String> availableLanguages() {
                return List.of("eng");
            }
        };
        TranslationService stubTranslation = (texts, sourceLang, targetLang) ->
                new TranslationOutcome(texts, "stub");

        ImageRenderService renderService = createRenderService();
        ResultImageStore resultStore = new ResultImageStore();
        ImageTranslationPipeline pipeline =
                new ImageTranslationPipeline(stubOcr, stubTranslation, renderService,
                        createLayoutEngine(), new com.example.demo.translate.TranslationValidator(),
                        new com.example.demo.config.TranslationProperties(),
                        resultStore, new com.example.demo.config.AppProperties(),
                        new com.example.demo.edit.EditSessionStore());

        TranslateResponse response = pipeline.translate(toMultipart(source), "auto", "zh-CN");

        assertEquals(1, response.lines().size());
        assertEquals("", response.lines().get(0).translated(),
                "R1M 应与原文相同且无实际语义，译文必须被丢弃");
        // 结果图应与原图逐像素一致：既然没有可回写的译文，就不应擦除或绘制任何内容
        // P0-3：响应体 image 是结果仓库下载地址，按 resultId 从仓库取回 PNG 字节
        BufferedImage result = ImageIO.read(new java.io.ByteArrayInputStream(
                resultStore.get(extractResultId(response.image()))));
        assertImagesEqual(source, result, "R1M 被回写到图片上");
    }

    /** 从下载地址 {@code /api/translate/{resultId}/image} 解析 resultId。 */
    private static String extractResultId(String imageUrl) {
        String prefix = "/api/translate/";
        String suffix = "/image";
        assertNotNull(imageUrl, "响应缺少结果图下载地址");
        assertTrue(imageUrl.startsWith(prefix) && imageUrl.endsWith(suffix),
                "image 字段应为结果仓库下载地址：" + imageUrl);
        return imageUrl.substring(prefix.length(), imageUrl.length() - suffix.length());
    }

    @Test
    @DisplayName("P1-01 空格与标点还原：粘连、重复引号、逗号后缺空格")
    void normalizeTextRestoresSpacing() {
        OcrResultRefiner refiner = new OcrResultRefiner(properties,
                createLayoutEngine(), new com.example.demo.config.LayoutProperties());
        assertEquals("Better Than", refiner.normalizeText("BetterThan"));
        assertEquals("WORLD’S", refiner.normalizeText("WORLD''S"));
        assertEquals("Best friends, siblings", refiner.normalizeText("Bestfriends,siblings"));
        assertEquals("iPhone 15", refiner.normalizeText("iPhone 15"));
        assertEquals("WORLD’S OKAYEST PERSON", refiner.normalizeText("WORLD’’S OKAYEST PERSON"));
        assertEquals("New 飞翔 Start", refiner.normalizeText("New飞翔Start"));
        // 第三批：CTC 吞掉的英文空格（详情图实测）
        assertEquals("Turn a tiny prank into a whole experience.",
                refiner.normalizeText("Turnatinyprankinto awholeexperience."));
        assertEquals("This one makes them work for the joke.",
                refiner.normalizeText("Thisonemakesthemworkforthejoke."));
        assertEquals("One box. Then another. Then another.",
                refiner.normalizeText("Onebox.Thenanother.Thenanother."));
        assertEquals("Real Gift Inside... Keep Opening.",
                refiner.normalizeText("RealGiftInside...KeepOpening."));
        assertEquals("6 Layers of Suspense", refiner.normalizeText("6Layers of Suspense"));
        assertEquals("Best friends, siblings, coworkers & chaos makers.",
                refiner.normalizeText("Bestfriends,siblings,cowo orkers&chaosmakers."));
        // 扩展词表来自 classpath:ocr-common-words.txt，新增词汇无需改代码
        assertEquals("Waterproof Bluetooth Speaker",
                refiner.normalizeText("WaterproofBluetoothSpeaker"));
        // 第四批（B 类）：词表补充后拆开详情图里的粘连串
        assertEquals("Reusable fun for the next victim.",
                refiner.normalizeText("Reusablefunfor thenextvictim."));
        // 图标边缘带进文字的装饰符号要剥掉
        assertEquals("Swap Laugh", refiner.normalizeText("Swap Laugh<"));
        assertEquals("Repeat!", refiner.normalizeText("_Repeat!"));
    }

    // ==================== 辅助方法 ====================

    /** 构造接入擦除门禁（阶段1）与版面 v2（阶段2）的渲染服务；LaMa 未加载时自动走色块降级。 */
    private static ImageRenderService createRenderService() {
        LamaProperties lamaProps = new LamaProperties();
        LamaInpaintService lama = new LamaInpaintService(lamaProps);
        InpaintQualityAuditor auditor = new InpaintQualityAuditor();
        // 回归测试不加载模型：关掉无损擦除，保持「LaMa 不可用 → 色块降级」的既有断言
        com.example.demo.config.RefineProperties refineProps = new com.example.demo.config.RefineProperties();
        refineProps.setEnabled(false);
        com.example.demo.inpaint.RefinedEraser refinedEraser =
                new com.example.demo.inpaint.RefinedEraser(lama, refineProps);
        com.example.demo.inpaint.InpaintGate gate =
                new com.example.demo.inpaint.InpaintGate(lama, refinedEraser, refineProps, auditor, lamaProps);
        return new ImageRenderService(lama, auditor, gate, lamaProps,
                createLayoutEngine(), new com.example.demo.config.LayoutProperties(),
                refinedEraser, refineProps, new ImageDamageDetector());
    }

    /** 构造版面引擎（layout.v2 默认关闭，保持旧行为）。 */
    private static com.example.demo.layout.LayoutEngine createLayoutEngine() {
        com.example.demo.layout.ScriptDetector detector = new com.example.demo.layout.ScriptDetector();
        com.example.demo.layout.TextBlockBuilder builder =
                new com.example.demo.layout.TextBlockBuilder(detector);
        com.example.demo.layout.LayoutPlanner planner = new com.example.demo.layout.LayoutPlanner();
        com.example.demo.layout.TextPainter painter = new com.example.demo.layout.TextPainter();
        return new com.example.demo.layout.LayoutEngine(builder, planner, painter,
                new com.example.demo.config.LayoutProperties());
    }

    private static List<OcrLine> recognize(String resource) throws IOException {
        try (InputStream in = FirstBatchRegressionTest.class.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(in, "缺少回归样本：" + resource);
            BufferedImage image = ImageIO.read(in);
            return ocrService.recognize(image, "auto");
        }
    }

    /** 识别文本不得出现小写紧贴大写、标点紧贴字母等粘连（驼峰品牌词除外）。 */
    private static void assertNoGluedText(List<OcrLine> lines) {
        for (OcrLine line : lines) {
            String text = line.getText();
            assertFalse(text.matches(".*[,;:!?][A-Za-z].*"), "标点后缺空格：" + text);
            assertFalse(text.contains("''") || text.contains("’’"), "重复引号未还原：" + text);
        }
    }

    private static void printLines(String label, List<OcrLine> lines) {
        System.out.println("[回归] " + label + " 识别 " + lines.size() + " 个语义单元");
        for (OcrLine line : lines) {
            System.out.printf("[回归]   %.2f %s %s%n", line.getConfidence(), line.getBounds(), line.getText());
        }
    }

    private static BufferedImage noisyImage(int width, int height, Rectangle textBox) {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(new Color(120, 140, 160));
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        Random random = new Random(20261126L);
        for (int y = 0; y < height; y += 3) {
            for (int x = 0; x < width; x += 3) {
                int delta = random.nextInt(31) - 15;
                int rgb = image.getRGB(x, y);
                int r = clamp(((rgb >> 16) & 0xFF) + delta);
                int gg = clamp(((rgb >> 8) & 0xFF) + delta);
                int b = clamp((rgb & 0xFF) + delta);
                image.setRGB(x, y, (r << 16) | (gg << 8) | b);
            }
        }
        // 文本框内画上「原文」笔画，确保场景与真实图片一致
        Graphics2D g2 = image.createGraphics();
        try {
            g2.setColor(Color.WHITE);
            g2.fillRect(textBox.x + 10, textBox.y + 20, textBox.width - 20, textBox.height - 40);
        } finally {
            g2.dispose();
        }
        return image;
    }

    private static int clamp(int value) {
        return Math.max(0, Math.min(255, value));
    }

    private static MockMultipartFile toMultipart(BufferedImage image) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return new MockMultipartFile("file", "regress.png", "image/png", out.toByteArray());
    }

    private static void assertImagesEqual(BufferedImage expected, BufferedImage actual, String message) {
        assertEquals(expected.getWidth(), actual.getWidth());
        assertEquals(expected.getHeight(), actual.getHeight());
        for (int y = 0; y < expected.getHeight(); y += 2) {
            for (int x = 0; x < expected.getWidth(); x += 2) {
                if ((expected.getRGB(x, y) & 0xFFFFFF) != (actual.getRGB(x, y) & 0xFFFFFF)) {
                    throw new AssertionError(message + "，首个差异像素 (" + x + "," + y + ")");
                }
            }
        }
    }
}
