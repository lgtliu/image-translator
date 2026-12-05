package com.example.demo.service;

import com.example.demo.config.LayoutProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.LayoutPlanner;
import com.example.demo.layout.ScriptDetector;
import com.example.demo.layout.StructureAnalyzer;
import com.example.demo.layout.TextBlockBuilder;
import com.example.demo.layout.TextPainter;
import com.example.demo.model.OcrLine;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 批量 OCR 探针：把目录内所有图片的原始输出与整理后结果导出为 JSON，
 * 便于逐图对照真实文案统计错识率。按需运行，不进入默认测试集。
 *
 * <pre>
 * ./mvnw -Dtest=NewSampleOcrProbeTest -Docr.probe.dir="目录" -Docr.probe.out="out.json" test
 * </pre>
 */
class NewSampleOcrProbeTest {

    @Test
    @EnabledIfSystemProperty(named = "ocr.probe.dir", matches = ".+")
    @DisplayName("探针：批量导出 OCR 原始与整理结果")
    void probe() throws Exception {
        String dir = System.getProperty("ocr.probe.dir");
        String out = System.getProperty("ocr.probe.out", "output/ocr-probe.json");
        boolean rawEnabled = !"false".equalsIgnoreCase(System.getProperty("ocr.probe.raw", "true"));

        PpOcrProperties properties = new PpOcrProperties();
        String smallDet = "models/ppocr-v6/small/det.onnx";
        if (new File(smallDet).isFile()) {
            properties.setDetModelPath(smallDet);
            properties.setRecModelPath("models/ppocr-v6/small/rec.onnx");
            properties.setRecCharDictPath("models/ppocr-v6/small/dict.txt");
        }
        properties.setDetThresh(Float.parseFloat(System.getProperty("ocr.det.thresh", "0.25")));
        properties.setDetBoxThresh(Float.parseFloat(System.getProperty("ocr.det.box", "0.3")));
        properties.setDetUnclipRatio(Float.parseFloat(System.getProperty("ocr.det.unclip", "1.5")));
        properties.setUpscaleScales(System.getProperty("ocr.scales", "1.0"));
        properties.setRecMinScore(Float.parseFloat(System.getProperty("ocr.min.score", "0.35")));

        LayoutProperties layout = new LayoutProperties();
        layout.setV2(true);
        layout.setReadingOrder("auto");
        ScriptDetector detector = new ScriptDetector();
        LayoutEngine engine = new LayoutEngine(new TextBlockBuilder(detector),
                new LayoutPlanner(layout), new TextPainter(), layout);
        OcrResultRefiner refiner = new OcrResultRefiner(properties, engine, layout,
                new StructureAnalyzer(layout));
        PpOcrService ocr = new PpOcrService(properties, refiner);
        ocr.init();
        assumeTrue(ocr.isAvailable(), "本地 PP-OCR 不可用");

        File[] files = new File(dir).listFiles((d, n) -> n.toLowerCase().endsWith(".jpg")
                || n.toLowerCase().endsWith(".png"));
        assumeTrue(files != null && files.length > 0, "目录内没有图片：" + dir);
        Arrays.sort(files, Comparator.comparing(File::getName));

        ObjectMapper mapper = new ObjectMapper();
        ObjectNode root = mapper.createObjectNode();
        root.put("dir", dir);
        ArrayNode images = root.putArray("images");
        int totalRaw = 0;
        int totalLines = 0;
        long totalMs = 0;

        for (File file : files) {
            BufferedImage image = ImageIO.read(file);
            assumeTrue(image != null, "图片无法解码：" + file);
            long start = System.currentTimeMillis();
            List<OcrLine> rawLines = rawEnabled ? ocr.recognizeUnrefined(image) : List.of();
            List<OcrLine> lines = refiner.refine(rawLines, image);
            long cost = System.currentTimeMillis() - start;
            totalRaw += rawLines.size();
            totalLines += lines.size();
            totalMs += cost;

            ObjectNode node = images.addObject();
            node.put("name", file.getName());
            node.put("width", image.getWidth());
            node.put("height", image.getHeight());
            node.put("rawCount", rawLines.size());
            node.put("lineCount", lines.size());
            node.put("costMs", cost);
            writeLines(node.putArray("raw"), rawLines);
            writeLines(node.putArray("lines"), lines);

            System.out.printf("[IMG] %s %dx%d raw=%d lines=%d %dms%n", file.getName(),
                    image.getWidth(), image.getHeight(), rawLines.size(), lines.size(), cost);
            for (OcrLine line : rawLines) {
                System.out.printf("[RAW] %.3f %s | %s%n",
                        line.getConfidence(), line.getBounds(), line.getText());
            }
            for (OcrLine line : lines) {
                System.out.printf("[LINE] %.3f %s | %s%n",
                        line.getConfidence(), line.getBounds(), line.getText());
            }
        }
        root.put("totalRaw", totalRaw);
        root.put("totalLines", totalLines);
        root.put("totalMs", totalMs);

        Path path = Path.of(out);
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        mapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), root);
        System.out.printf("[SUMMARY] 图片 %d 张，原始 %d 行，整理后 %d 行，总耗时 %dms，输出 %s%n",
                files.length, totalRaw, totalLines, totalMs, path.toAbsolutePath());
    }

    private void writeLines(ArrayNode array, List<OcrLine> lines) {
        for (OcrLine line : lines) {
            ObjectNode node = array.addObject();
            node.put("text", line.getText());
            node.put("score", line.getConfidence());
            node.put("x", line.getBounds().x);
            node.put("y", line.getBounds().y);
            node.put("w", line.getBounds().width);
            node.put("h", line.getBounds().height);
            node.put("parts", line.getParts() == null ? 0 : line.getParts().size());
        }
    }

    @SuppressWarnings("unused")
    private static List<String> names(List<OcrLine> lines) {
        List<String> out = new ArrayList<>();
        for (OcrLine line : lines) {
            out.add(line.getText());
        }
        return out;
    }
}
