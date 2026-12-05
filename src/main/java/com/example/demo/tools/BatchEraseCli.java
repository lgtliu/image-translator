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
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 批量「OCR 定框 + 无损擦除」工具。
 *
 * <p>RefineBatchCli 需要手工框，适合单点对照；本工具用本地 PP-OCR 自动定框，
 * 适合整批素材（主图 + 详情）的擦除回归：框由真实文字检测给出，
 * 与网页链路的输入一致，因此能复现线上同一处缺陷。</p>
 *
 * <p>用法：</p>
 * <pre>
 * java -cp target/classes;依赖... com.example.demo.tools.BatchEraseCli \
 *      --src 素材目录 --out output/batch-erase --ocr small \
 *      --boxes-out output/batch-erase/boxes.json
 * </pre>
 */
public final class BatchEraseCli {

    public static void main(String[] args) throws Exception {
        String src = arg(args, "--src", ".");
        String out = arg(args, "--out", "output/batch-erase");
        String ocrLevel = arg(args, "--ocr", "small");
        String model = arg(args, "--model", "models/lama/lama-manga-dynamic-sim.onnx");
        String lang = arg(args, "--lang", "zh");
        String boxesOut = arg(args, "--boxes-out", "");
        float quality = Float.parseFloat(arg(args, "--quality", "0.95"));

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
        if (!ocr.isAvailable()) throw new IllegalStateException("PP-OCR 未能加载：" + ocrDir);

        LamaProperties lamaProps = new LamaProperties();
        lamaProps.setModelPath(model);
        lamaProps.setPreload(true);
        LamaInpaintService lama = new LamaInpaintService(lamaProps);
        lama.init();

        RefineProperties rp = new RefineProperties();
        rp.setEnabled(true);
        rp.setVerbose(has(args, "--verbose"));
        RefinedEraser eraser = new RefinedEraser(lama, rp);

        File dir = new File(src);
        File[] files = dir.listFiles((d, n) -> n.toLowerCase().matches(".*\\.(jpg|jpeg|png)$"));
        if (files == null || files.length == 0) {
            System.out.println("[skip] 目录里没有图片：" + src);
            return;
        }
        java.util.Arrays.sort(files);

        ObjectMapper om = new ObjectMapper();
        ObjectNode allBoxes = om.createObjectNode();
        long tAll = System.currentTimeMillis();
        for (File img : files) {
            String name = img.getName();
            BufferedImage source = ImageIO.read(img);
            if (source == null) { System.out.println("[skip] 读不了 " + name); continue; }
            long t0 = System.currentTimeMillis();
            List<OcrLine> lines = ocr.recognize(source, lang);
            List<Rectangle> boxes = new ArrayList<>();
            ArrayNode arr = om.createArrayNode();
            for (OcrLine line : lines) {
                // 生产链路：合并后的语义单元只用于翻译，擦除/绘制要还原成原始视觉行
                List<OcrLine> parts = line.getParts();
                if (parts.size() >= 2) {
                    for (OcrLine part : parts) {
                        addEraseBox(part, source, boxes, arr, om);
                    }
                } else {
                    addEraseBox(line, source, boxes, arr, om);
                }
            }
            allBoxes.set(name, arr);
            long tOcr = System.currentTimeMillis() - t0;

            BufferedImage erased = eraser.erase(source, boxes);
            String base = name.replaceAll("\\.[^.]+$", "");
            writeJpeg(erased, new File(out, base + "_erased.jpg"), quality);
            System.out.printf("[ok] %-14s %2d 框  OCR %5d ms  擦除 %5d ms%n",
                    name, boxes.size(), tOcr, System.currentTimeMillis() - t0 - tOcr);
        }
        if (!boxesOut.isEmpty()) {
            new File(boxesOut).getParentFile().mkdirs();
            om.writerWithDefaultPrettyPrinter().writeValue(new File(boxesOut), allBoxes);
        }
        System.out.printf("完成：%d 张，总耗时 %d ms → %s%n", files.length,
                System.currentTimeMillis() - tAll, new File(out).getAbsolutePath());
    }

    /** 与 ImageRenderService 对齐的行框：横向 +12，纵向按行高补足投影/字影。 */
    private static void addEraseBox(OcrLine line, BufferedImage source,
                                    List<Rectangle> boxes, ArrayNode arr, ObjectMapper om) {
        Rectangle raw = line.getBounds();
        if (raw.width < 4 || raw.height < 4) return;
        String text = line.getText();
        if (isLogo(text)) return;
        /*
         * 生产链路里 OCRLine 保留词/字级小框；合并出的大框（柴犬主图-4 的「立体设计」
         * 637×278）直接擦会连狗头一起抹掉。优先用词级小框，只有没有词框时才回到行框。
         */
        List<Rectangle> words = line.getWordBoxes();
        if (words.size() >= 2) {
            for (Rectangle r : words) addEraseBox(text, r, source, boxes, arr, om, true);
            return;
        }
        // 竖排/合并框（柴犬主图-4「立体设计」637×278）先用边缘投影收紧到文字带，避免擦到商品
        if (raw.height > 150 && raw.width > 250) {
            Rectangle tight = tightenTextBand(source, raw);
            if (tight == null) return;
            addEraseBox(text, tight, source, boxes, arr, om, false);
            return;
        }
        addEraseBox(text, raw, source, boxes, arr, om, true);
    }

    private static void addEraseBox(String text, Rectangle raw, BufferedImage source,
                                    List<Rectangle> boxes, ArrayNode arr, ObjectMapper om,
                                    boolean guardHuge) {
        if (guardHuge && raw.height > 150 && raw.width > 250) return;
        int top = guardHuge ? Math.max(6, raw.height / 5) : 6;
        boolean topTitle = raw.y < source.getHeight() * 0.30
                && raw.width < source.getWidth() * 0.60
                && text.length() <= 10 && raw.height <= 100;
        int bottom = guardHuge
                ? Math.max(18, (int) (raw.height * (topTitle ? 2.45 : 0.55))) : 10;
        Rectangle b = new Rectangle(raw.x - 12, raw.y - top,
                raw.width + 24, raw.height + top + bottom)
                .intersection(new Rectangle(0, 0, source.getWidth(), source.getHeight()));
        if (b.width < 4 || b.height < 4) return;
        // 同一行被 parts 重复带入时只留一个
        for (Rectangle old : boxes) {
            if (Math.abs(old.x - b.x) < 4 && Math.abs(old.y - b.y) < 4
                    && Math.abs(old.width - b.width) < 4 && Math.abs(old.height - b.height) < 4) return;
        }
        boxes.add(b);
        ObjectNode n = arr.addObject();
        n.put("x", b.x); n.put("y", b.y); n.put("w", b.width); n.put("h", b.height);
        n.put("t", text);
    }

    /** 商品 logo / 品牌词保护：这些短词不能再被当正文擦掉。 */

    /**
     * 在超大合并框内用亮度边缘的行投影找文字带：只保留顶部第一段连续高边缘行，
     * 再取该带的边缘 x 范围，得到真正字形框。找不到则返回 null（保留原样）。
     */
    private static Rectangle tightenTextBand(BufferedImage img, Rectangle raw) {
        int x0 = Math.max(0, raw.x), y0 = Math.max(0, raw.y);
        int x1 = Math.min(img.getWidth(), raw.x + raw.width);
        int y1 = Math.min(img.getHeight(), raw.y + raw.height);
        int limitY = Math.min(y1, y0 + (int) (raw.height * 0.62));
        /*
         * 白色字标题：直接在左上 70% × 上 60% 区域取高亮像素包围盒。
         * 柴犬主图-4 的白字「立体设计」在左上，商品白边在右侧，不会被并进来。
         */
        int wx0 = x1, wy0 = y1, wx1 = x0, wy1 = y0, white = 0;
        int wxLimit = Math.min(x1, x0 + (int) ((x1 - x0) * 0.86));
        for (int y = y0; y < limitY; y++)
            for (int x = x0; x < wxLimit; x++) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
                int xl = Math.max(1, x - 7), xr = Math.min(img.getWidth() - 1, x + 7);
                int yu = Math.max(1, y - 7), yd = Math.min(img.getHeight() - 1, y + 7);
                int darkNear = Math.min(Math.min(lum(img.getRGB(xl, y)), lum(img.getRGB(xr, y))),
                        Math.min(lum(img.getRGB(x, yu)), lum(img.getRGB(x, yd))));
                if (r > 218 && g > 218 && b > 218 && darkNear < 100) {
                    white++;
                    wx0 = Math.min(wx0, x); wx1 = Math.max(wx1, x);
                    wy0 = Math.min(wy0, y); wy1 = Math.max(wy1, y);
                }
            }
        long scanArea = (long) (wxLimit - x0) * Math.max(1, limitY - y0);
        if (white > 120 && white < scanArea * 0.30 && wy1 - wy0 > 10 && wx1 - wx0 > 20) {
            int capH = (int) (raw.height * 0.80);
            int hh = Math.min(wy1 - wy0 + 78, capH);
            return new Rectangle(Math.max(0, wx0 - 22), Math.max(0, wy0 - 22),
                    Math.min(img.getWidth() - wx0 + 22, wx1 - wx0 + 68), hh);
        }
        int[] count = new int[y1 - y0];
        for (int y = Math.max(1, y0); y < limitY - 1; y++) {
            int c = 0;
            for (int x = Math.max(1, x0); x < x1 - 1; x++) {
                int l = lum(img.getRGB(x, y));
                int d = Math.max(Math.abs(l - lum(img.getRGB(x - 1, y))),
                        Math.abs(l - lum(img.getRGB(x, y - 1))));
                if (d > 38) c++;
            }
            count[y - y0] = c;
        }
        int need = Math.max(8, (x1 - x0) / 60);
        int bestStart = -1, bestLen = 0;
        for (int i = 0; i < count.length; i++) {
            if (count[i] < need) continue;
            int j = i;
            while (j < count.length && count[j] >= need) j++;
            if (j - i > bestLen) { bestLen = j - i; bestStart = i; }
            i = j;
        }
        if (bestStart < 0 || bestLen < 12) return null;
        int ty0 = y0 + bestStart, ty1 = y0 + bestStart + bestLen;
        int tx0 = x1, tx1 = x0;
        for (int y = ty0; y < ty1; y++)
            for (int x = Math.max(1, x0); x < x1 - 1; x++) {
                int l = lum(img.getRGB(x, y));
                int d = Math.max(Math.abs(l - lum(img.getRGB(x - 1, y))),
                        Math.abs(l - lum(img.getRGB(x, y - 1))));
                if (d > 38) { tx0 = Math.min(tx0, x); tx1 = Math.max(tx1, x); }
            }
        if (tx1 <= tx0) return null;
        return new Rectangle(Math.max(0, tx0 - 10), Math.max(0, ty0 - 10),
                Math.min(img.getWidth() - tx0 + 10, tx1 - tx0 + 22),
                Math.min(img.getHeight() - ty0 + 10, bestLen + 22));
    }

    private static int lum(int rgb) {
        int r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
        return (r * 30 + g * 59 + b * 11) / 100;
    }

    private static boolean isLogo(String text) {
        if (text == null) return false;
        String t = text.trim().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]+", " ").trim();
        String c = t.replace(" ", "");
        for (String logo : Set.of("BEST", "FOCUS", "SPARK", "SINCE1993")) {
            if (c.equals(logo) || c.startsWith(logo) || c.endsWith(logo)
                    || c.contains(logo)) return true;
        }
        return false;
    }

    private static String arg(String[] args, String key, String def) {
        for (int i = 0; i + 1 < args.length; i++)
            if (args[i].equals(key)) return args[i + 1];
        return def;
    }

    private static boolean has(String[] args, String key) {
        for (String a : args) if (a.equals(key)) return true;
        return false;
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
}



