package com.example.demo.tools;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.LayoutProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.config.RefineProperties;
import com.example.demo.inpaint.RefinedEraser;
import com.example.demo.layout.LayoutEngine;
import com.example.demo.layout.LayoutPlanner;
import com.example.demo.layout.ScriptDetector;
import com.example.demo.layout.StructureAnalyzer;
import com.example.demo.layout.TextBlockBuilder;
import com.example.demo.layout.TextPainter;
import com.example.demo.model.OcrLine;
import com.example.demo.service.LamaInpaintService;
import com.example.demo.service.OcrResultRefiner;
import com.example.demo.service.PpOcrService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

/**
 * Mask 调参探针：OCR 定框 → RefinedEraser 擦除，同时导出
 * 最终掩膜（mask.png）、掩膜叠加图（overlay.png，红色=将重绘，绿框=OCR 框）与擦除图。
 *
 * <p>用途：判断「过擦」（掩膜吃了树林/商品/图标）和「欠擦」（笔画/辉光留在框内），
 * 比只看 erased.jpg 更直观。输出不参与线上链路。</p>
 *
 * <pre>
 * java -Xmx3g -cp "target/classes;依赖..." com.example.demo.tools.MaskProbeCli \
 *      --src target/ocr-samples3/wood/detail --out output/mask-probe/wood-detail
 * </pre>
 */
public final class MaskProbeCli {

    public static void main(String[] args) throws Exception {
        String src = arg(args, "--src", ".");
        String out = arg(args, "--out", "output/mask-probe");
        String ocrLevel = arg(args, "--ocr", "small");
        String model = arg(args, "--model", "models/lama/lama-manga-dynamic-sim.onnx");
        float quality = Float.parseFloat(arg(args, "--quality", "0.95"));
        int limit = Integer.parseInt(arg(args, "--limit", "0"));

        new File(out).mkdirs();

        PpOcrProperties pp = new PpOcrProperties();
        String ocrDir = "models/ppocr-v6/" + ocrLevel;
        pp.setDetModelPath(ocrDir + "/det.onnx");
        pp.setRecModelPath(ocrDir + "/rec.onnx");
        pp.setRecCharDictPath(ocrDir + "/dict.txt");

        LayoutProperties lp = new LayoutProperties();
        LayoutEngine le = new LayoutEngine(new TextBlockBuilder(new ScriptDetector()),
                new LayoutPlanner(lp), new TextPainter(), lp);
        OcrResultRefiner refiner = new OcrResultRefiner(pp, le, lp, new StructureAnalyzer(lp));
        PpOcrService ocr = new PpOcrService(pp, refiner);
        ocr.init();
        if (!ocr.isAvailable()) {
            throw new IllegalStateException("PP-OCR 未能加载：" + ocrDir);
        }

        LamaProperties lamaProps = new LamaProperties();
        lamaProps.setModelPath(model);
        lamaProps.setPreload(true);
        LamaInpaintService lama = new LamaInpaintService(lamaProps);
        lama.init();

        RefineProperties rp = new RefineProperties();
        rp.setEnabled(true);
        rp.setVerbose(true);
        String maskBg = arg(args, "--mask-bg", "");
        if (!maskBg.isEmpty()) rp.setMaskBg(maskBg);
        double maskRatio = Double.parseDouble(arg(args, "--mask-ratio", "-1"));
        if (maskRatio >= 0) rp.setMaskThresholdRatio(maskRatio);
        rp.setMaskDropLargeComponents(Boolean.parseBoolean(arg(args, "--mask-drop-blobs", "false")));
        int glow1 = Integer.parseInt(arg(args, "--mask-glow1", String.valueOf(rp.getMaskGlow1())));
        int glow2 = Integer.parseInt(arg(args, "--mask-glow2", String.valueOf(rp.getMaskGlow2())));
        rp.setMaskGlow1(glow1);
        rp.setMaskGlow2(glow2);
        int grow = Integer.parseInt(arg(args, "--mask-grow", String.valueOf(rp.getMaskGrow())));
        rp.setMaskGrow(grow);
        double inkDelta = Double.parseDouble(arg(args, "--mask-ink-delta", "0"));
        rp.setMaskInkDelta(inkDelta);
        rp.setMaskPhotoEnabled(Boolean.parseBoolean(arg(args, "--mask-photo", "false")));
        int photoGrow = Integer.parseInt(arg(args, "--mask-photo-grow", String.valueOf(rp.getMaskPhotoGrow())));
        rp.setMaskPhotoGrow(photoGrow);
        RefinedEraser eraser = new RefinedEraser(lama, rp);

        File dir = new File(src);
        File[] files = dir.listFiles((d, n) -> n.toLowerCase().matches(".*\\.(jpg|jpeg|png)$"));
        if (files == null || files.length == 0) {
            System.out.println("[skip] 目录里没有图片：" + src);
            return;
        }
        Arrays.sort(files);
        if (limit > 0 && files.length > limit) {
            files = Arrays.copyOf(files, limit);
        }

        ObjectMapper om = new ObjectMapper();
        ObjectNode allBoxes = om.createObjectNode();
        long tAll = System.currentTimeMillis();
        for (File img : files) {
            String name = img.getName();
            BufferedImage source = ImageIO.read(img);
            if (source == null) {
                System.out.println("[skip] 读不了 " + name);
                continue;
            }
            long t0 = System.currentTimeMillis();
            List<OcrLine> lines = ocr.recognize(source, "zh");
            List<Rectangle> boxes = new ArrayList<>();
            ArrayNode arr = om.createArrayNode();
            for (OcrLine line : lines) {
                Rectangle b = line.getBounds();
                if (b.width < 4 || b.height < 4) {
                    continue;
                }
                boxes.add(b);
                ObjectNode n = arr.addObject();
                n.put("x", b.x);
                n.put("y", b.y);
                n.put("w", b.width);
                n.put("h", b.height);
                n.put("t", line.getText());
            }
            allBoxes.set(name, arr);
            long tOcr = System.currentTimeMillis() - t0;

            byte[] mask = new byte[source.getWidth() * source.getHeight()];
            BufferedImage erased = eraser.erase(source, boxes, 0, mask);

            String base = name.replaceAll("\\.[^.]+$", "");
            writeJpeg(erased, new File(out, base + "_erased.jpg"), quality);
            writeMask(mask, source.getWidth(), source.getHeight(), new File(out, base + "_mask.png"));
            writeOverlay(source, boxes, mask, new File(out, base + "_overlay.png"));

            int maskPixels = 0;
            for (byte v : mask) {
                if (v != 0) maskPixels++;
            }
            System.out.printf("[ok] %-14s %2d 框  OCR %5d ms  擦除 %5d ms  mask %d px%n",
                    name, boxes.size(), tOcr, System.currentTimeMillis() - t0 - tOcr, maskPixels);
        }
        om.writerWithDefaultPrettyPrinter().writeValue(new File(out, "boxes.json"), allBoxes);
        System.out.printf("完成：%d 张，总耗时 %d ms → %s%n", files.length,
                System.currentTimeMillis() - tAll, new File(out).getAbsolutePath());
    }

    private static void writeMask(byte[] mask, int w, int h, File f) throws Exception {
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        java.awt.image.WritableRaster raster = image.getRaster();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                raster.setSample(x, y, 0, mask[y * w + x] == 0 ? 0 : 255);
            }
        }
        ImageIO.write(image, "png", f);
    }

    private static void writeOverlay(BufferedImage source, List<Rectangle> boxes, byte[] mask, File f)
            throws Exception {
        BufferedImage overlay = new BufferedImage(source.getWidth(), source.getHeight(),
                BufferedImage.TYPE_INT_RGB);
        Graphics2D g = overlay.createGraphics();
        try {
            g.drawImage(source, 0, 0, null);
        } finally {
            g.dispose();
        }
        int[] px = ((DataBufferInt) overlay.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < px.length && i < mask.length; i++) {
            if (mask[i] == 0) continue;
            int c = px[i];
            int r = (c >> 16) & 0xFF;
            int gg = (c >> 8) & 0xFF;
            int b = c & 0xFF;
            px[i] = ((int) (r * 0.55 + 255 * 0.45) << 16)
                    | ((int) (gg * 0.55 + 40 * 0.45) << 8)
                    | (int) (b * 0.55 + 40 * 0.45);
        }
        Graphics2D g2 = overlay.createGraphics();
        try {
            g2.setColor(new Color(0, 255, 90));
            g2.setStroke(new BasicStroke(2f));
            for (Rectangle box : boxes) {
                g2.drawRect(box.x, box.y, box.width - 1, box.height - 1);
            }
        } finally {
            g2.dispose();
        }
        ImageIO.write(overlay, "png", f);
    }

    private static void writeJpeg(BufferedImage img, File f, float quality) throws Exception {
        Iterator<ImageWriter> it = ImageIO.getImageWritersByFormatName("jpeg");
        ImageWriter w = it.next();
        ImageWriteParam p = w.getDefaultWriteParam();
        p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        p.setCompressionQuality(quality);
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(f)) {
            w.setOutput(ios);
            w.write(null, new IIOImage(img, null, null), p);
        } finally {
            w.dispose();
        }
    }

    private static String arg(String[] args, String key, String def) {
        for (int i = 0; i + 1 < args.length; i++) {
            if (args[i].equals(key)) {
                return args[i + 1];
            }
        }
        return def;
    }
}
