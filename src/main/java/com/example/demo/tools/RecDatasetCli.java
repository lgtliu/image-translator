package com.example.demo.tools;

import com.example.demo.config.LayoutProperties;
import com.example.demo.config.PpOcrProperties;
import com.example.demo.layout.*;
import com.example.demo.model.OcrLine;
import com.example.demo.service.OcrResultRefiner;
import com.example.demo.service.PpOcrService;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.List;

/**
 * OCR rec 训练集生成器：批量识别 → 按行裁切 → 输出「图片 + 标签」。
 *
 * <p>输出到 {@code --out}：</p>
 * <ul>
 *   <li>{@code images/*.jpg}：每行一张，等比缩放到高 {@code --height}（默认 48，PP-OCR rec 输入高）；</li>
 *   <li>{@code train.txt}：{@code images/xxx.jpg\t文本}，PaddleOCR rec 直接可用；</li>
 *   <li>{@code low.txt}：置信度低于阈值的行（含图片名、识别文本、分数），供人工校对；</li>
 *   <li>{@code overwide.txt}：宽高比 &gt; 20 的行（rec 训练会过度压缩，建议单独处理或丢弃）。</li>
 * </ul>
 *
 * <p>用法：</p>
 * <pre>
 * java -cp target/classes;依赖... com.example.demo.tools.RecDatasetCli \
 *      --src "目录A;目录B" --out output/rec-train --ocr small --lang ch --min-score 0.95
 * </pre>
 */
public final class RecDatasetCli {

    public static void main(String[] args) throws Exception {
        String src = arg(args, "--src", ".");
        String out = arg(args, "--out", "output/rec-train");
        String ocrLevel = arg(args, "--ocr", "small");
        String lang = arg(args, "--lang", "ch");
        double minScore = Double.parseDouble(arg(args, "--min-score", "0.95"));
        int height = Integer.parseInt(arg(args, "--height", "48"));
        int pad = Integer.parseInt(arg(args, "--pad", "4"));

        File outDir = new File(out);
        File imgDir = new File(outDir, "images");
        imgDir.mkdirs();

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

        List<File> files = new ArrayList<>();
        for (String s : src.split("[;,]")) {
            File d = new File(s.trim());
            if (!d.isDirectory()) continue;
            collect(d, files);
        }
        if (files.isEmpty()) { System.out.println("[skip] 没有图片：" + src); return; }
        files.sort(Comparator.comparing(File::getAbsolutePath));

        int lines = 0, lowCount = 0, wideCount = 0, imgCount = 0;
        Map<String, Integer> used = new HashMap<>();
        try (PrintWriter train = new PrintWriter(new File(outDir, "train.txt"), StandardCharsets.UTF_8);
             PrintWriter low = new PrintWriter(new File(outDir, "low.txt"), StandardCharsets.UTF_8);
             PrintWriter wide = new PrintWriter(new File(outDir, "overwide.txt"), StandardCharsets.UTF_8)) {
            for (File f : files) {
                BufferedImage src0 = ImageIO.read(f);
                if (src0 == null) continue;
                imgCount++;
                String tag = productTag(f.getAbsolutePath()) + "-" + f.getName().replaceAll("\\.[^.]+$", "");
                List<OcrLine> ocrLines = ocr.recognize(src0, lang);
                int idx = 0;
                for (OcrLine line : ocrLines) {
                    String text = line.getText() == null ? "" : line.getText().trim();
                    if (text.isEmpty()) continue;
                    Rectangle b = line.getBounds();
                    if (b.width < 6 || b.height < 6) continue;
                    int x0 = Math.max(0, b.x - pad), y0 = Math.max(0, b.y - pad);
                    int x1 = Math.min(src0.getWidth(), b.x + b.width + pad);
                    int y1 = Math.min(src0.getHeight(), b.y + b.height + pad);
                    BufferedImage crop = src0.getSubimage(x0, y0, x1 - x0, y1 - y0);
                    BufferedImage scaled = resizeHeight(crop, height);
                    String base = tag + "_L" + idx++;
                    int dup = used.merge(base, 1, Integer::sum);
                    if (dup > 1) base = base + "_" + dup;
                    String rel = "images/" + base + ".jpg";
                    ImageIO.write(scaled, "jpg", new File(imgDir, base + ".jpg"));
                    train.println(rel + "\t" + text);
                    lines++;
                    if (line.getConfidence() < minScore) {
                        low.println(rel + "\t" + text + "\t" + String.format("%.3f", line.getConfidence()));
                        lowCount++;
                    }
                    if (scaled.getWidth() > height * 20) {
                        wide.println(rel + "\t" + scaled.getWidth() + "x" + scaled.getHeight() + "\t" + text);
                        wideCount++;
                    }
                }
                System.out.printf("[ok] %-16s %2d 行  %s%n", f.getName(), idx, f.getParentFile().getName());
            }
        }
        System.out.printf("完成：%d 张图 → %d 行样本（低置信 %d，超宽 %d）→ %s%n",
                imgCount, lines, lowCount, wideCount, outDir.getAbsolutePath());
    }

    /**
     * 商品前缀：从路径里取第一个 {@code 1688_数字} 或 ≥10 位数字串。
     *
     * <p>不同商品的图常同名（详情-1、主图-2），不加前缀会在 images/ 里互相覆盖，
     * 而 train.txt 里的标签还是各自的——直接训就是「同图多标签」，整批学废。</p>
     */
    private static String productTag(String path) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(1688_\\d{6,}|\\d{10,})").matcher(path);
        return m.find() ? m.group(1) : "p" + Integer.toHexString(path.hashCode());
    }

    private static void collect(File dir, List<File> out) {
        File[] fs = dir.listFiles();
        if (fs == null) return;
        Arrays.sort(fs);
        for (File f : fs) {
            if (f.isDirectory()) collect(f, out);
            else if (f.getName().toLowerCase().matches(".*\\.(jpg|jpeg|png)$")) out.add(f);
        }
    }

    /** 等比缩放到指定高度，双线性插值，保持文字的灰阶连续。 */
    private static BufferedImage resizeHeight(BufferedImage in, int h) {
        if (in.getHeight() == h && in.getWidth() <= h * 40) return in;
        double s = (double) h / in.getHeight();
        int w = Math.max(1, (int) Math.round(in.getWidth() * s));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(in, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static String arg(String[] args, String key, String def) {
        for (int i = 0; i + 1 < args.length; i++)
            if (args[i].equals(key)) return args[i + 1];
        return def;
    }
}
