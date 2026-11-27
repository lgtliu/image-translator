package com.example.demo.tools;

import com.example.demo.config.LamaProperties;
import com.example.demo.config.RefineProperties;
import com.example.demo.inpaint.RefinedEraser;
import com.example.demo.service.LamaInpaintService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import javax.imageio.IIOImage;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * 无损擦除回归工具：给定「图片 + 文本框 JSON」，直接跑 RefinedEraser 并输出擦除图。
 *
 * <p>用途：不启动 Web 服务、不依赖 OCR 账号，就能对同一批素材做算法 A/B 对比
 * （把 {@code inpaint.refine.enabled=false} 时的旧 LaMa 结果与本工具输出并排看）。</p>
 *
 * <p>用法：</p>
 * <pre>
 * java -cp target/classes;依赖... com.example.demo.tools.RefineBatchCli \
 *      --src 输出目录/原图 --boxes boxes.json --out 输出目录/refine \
 *      --model models/lama/lama-manga-dynamic-sim.onnx
 * </pre>
 *
 * <p>boxes.json 结构：{@code {"详情-1.jpg":[{"x":44,"y":58,"w":502,"h":156}, ...], ...}}</p>
 */
public final class RefineBatchCli {

    public static void main(String[] args) throws Exception {
        String src = arg(args, "--src", ".");
        String out = arg(args, "--out", "output/refine");
        String boxesFile = arg(args, "--boxes", "boxes.json");
        String model = arg(args, "--model", "models/lama/lama-manga-dynamic-sim.onnx");
        float quality = Float.parseFloat(arg(args, "--quality", "0.97"));
        boolean legacy = has(args, "--legacy");

        new File(out).mkdirs();

        LamaProperties lamaProps = new LamaProperties();
        lamaProps.setModelPath(model);
        LamaInpaintService lama = new LamaInpaintService(lamaProps);
        lama.init();

        RefineProperties refineProps = new RefineProperties();
        refineProps.setEnabled(true);
        refineProps.setVerbose(true);
        RefinedEraser eraser = new RefinedEraser(lama, refineProps);

        ObjectMapper om = new ObjectMapper();
        JsonNode root = om.readTree(new File(boxesFile));

        Iterator<String> names = root.fieldNames();
        int done = 0;
        while (names.hasNext()) {
            String name = names.next();
            File img = new File(src, name);
            if (!img.exists()) {
                System.out.println("[skip] " + name + " 不存在");
                continue;
            }
            List<Rectangle> boxes = new ArrayList<>();
            for (JsonNode b : root.get(name)) {
                boxes.add(new Rectangle(b.get("x").asInt(), b.get("y").asInt(),
                        b.get("w").asInt(), b.get("h").asInt()));
            }
            BufferedImage source = ImageIO.read(img);
            long t0 = System.currentTimeMillis();
            BufferedImage erased = legacy ? lama.inpaint(source, boxes, 0) : eraser.erase(source, boxes);
            String base = name.replaceAll("\\.[^.]+$", "");
            writeJpeg(erased, new File(out, base + (legacy ? "_legacy.jpg" : "_erased.jpg")), quality);
            System.out.printf("[ok] %s  %d 框  %d ms%n", name, boxes.size(),
                    System.currentTimeMillis() - t0);
            done++;
        }
        System.out.println("完成：" + done + " 张 → " + new File(out).getAbsolutePath());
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
