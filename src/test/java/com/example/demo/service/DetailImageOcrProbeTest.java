package com.example.demo.service;

import com.example.demo.config.LayoutProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.LayoutPlanner;
import com.example.demo.layout.ScriptDetector;
import com.example.demo.layout.StructureAnalyzer;
import com.example.demo.layout.TextBlockBuilder;
import com.example.demo.layout.TextPainter;
import com.example.demo.model.LineStructure;
import com.example.demo.model.OcrLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.List;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 商品详情图 OCR 诊断探针（按需运行，不进入默认测试集）。
 *
 * <p>运行方式：</p>
 * <pre>./mvnw -Dtest=DetailImageOcrProbeTest -Docr.detail.dir="图片目录" test</pre>
 *
 * <p>逐张输出识别文本、框坐标与第三批结构标注，便于对照真实排版调参。</p>
 */
class DetailImageOcrProbeTest {

    @Test
    @EnabledIfSystemProperty(named = "ocr.detail.dir", matches = ".+")
    @DisplayName("诊断：详情图 OCR 文本与结构标注")
    void probeDetailImages() throws Exception {
        String dir = System.getProperty("ocr.detail.dir");
        PpOcrProperties properties = new PpOcrProperties();
        String smallDet = "models/ppocr-v6/small/det.onnx";
        if (new File(smallDet).isFile()) {
            properties.setDetModelPath(smallDet);
            properties.setRecModelPath("models/ppocr-v6/small/rec.onnx");
            properties.setRecCharDictPath("models/ppocr-v6/small/dict.txt");
        }
        properties.setDetThresh(0.25f);
        properties.setDetBoxThresh(0.3f);
        properties.setDetUnclipRatio(1.5f);
        properties.setUpscaleScales("1.0");
        properties.setRecMinScore(0.35f);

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

        for (int i = 1; i <= 5; i++) {
            File file = new File(dir, "详情-" + i + ".jpg");
            assumeTrue(file.isFile(), "缺少图片：" + file);
            BufferedImage image = ImageIO.read(file);
            long start = System.currentTimeMillis();
            List<OcrLine> rawLines = Boolean.getBoolean("ocr.raw")
                    ? ocr.recognizeUnrefined(image) : List.of();
            List<OcrLine> lines = rawLines.isEmpty()
                    ? ocr.recognize(image, "auto")
                    : refiner.refine(rawLines, image);
            System.out.printf("[PROBE] ==== 详情-%d %dx%d，原始 %d 行，%d 个语义单元，%dms ====%n",
                    i, image.getWidth(), image.getHeight(), rawLines.size(), lines.size(),
                    System.currentTimeMillis() - start);
            for (OcrLine raw : rawLines) {
                System.out.printf("[RAW] %.2f %s | %s%n",
                        raw.getConfidence(), raw.getBounds(), raw.getText());
            }
            for (OcrLine line : lines) {
                LineStructure s = line.getStructure();
                System.out.printf("[PROBE] %.2f %s parts=%d para=%d/%d align=%s table=%d(%d,%d) | %s%n",
                        line.getConfidence(), line.getBounds(), line.getParts().size(),
                        s.paragraphId(), s.lineInParagraph(), s.alignment(),
                        s.tableId(), s.tableRow(), s.tableCol(), line.getText());
            }
        }
    }
}
