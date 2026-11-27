package com.example.demo.export;

import com.example.demo.config.ExportProperties;
import com.example.demo.exception.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.List;

/**
 * 结果导出服务（方案 3.7，P1-07：固定 PNG、体积放大）。
 *
 * <p>职责：</p>
 * <ol>
 *   <li><b>按格式编码</b>：支持 png / jpeg / webp / bmp；JPEG 显式设置编码质量
 *       （默认 0.85），避免 ImageIO 默认质量导致的体积放大；</li>
 *   <li><b>JPG 无 alpha 通道</b>：带透明的图先铺白底再编码，防止出现黑色背景；</li>
 *   <li><b>WebP 回退</b>：运行环境缺少 WebP writer 时自动回退 PNG；</li>
 *   <li><b>规范文件名</b>：{@code 原图名-目标语言.扩展名}（方案 S12）。</li>
 * </ol>
 */
@Service
public class ImageExportService {

    private static final Logger log = LoggerFactory.getLogger(ImageExportService.class);

    /** 导出结果：编码后的字节、MIME 类型与文件扩展名。 */
    public record Exported(byte[] bytes, String mimeType, String extension) {
    }

    private final ExportProperties properties;

    public ImageExportService(ExportProperties properties) {
        this.properties = properties;
    }

    /**
     * 决定实际使用的导出格式。
     *
     * @param requested        请求指定的格式（可空，空则沿用原图格式）
     * @param originalFilename 原图文件名，用于推断默认格式
     * @return 规范化后的小写格式名：png / jpeg / bmp / webp（不支持时回退 png）
     */
    public String resolveFormat(String requested, String originalFilename) {
        String format = requested;
        if (format == null || format.isBlank() || "auto".equalsIgnoreCase(format)) {
            format = extensionOf(originalFilename);
        }
        format = format.toLowerCase();
        // jpg 是 jpeg 的常用别名，统一为 ImageIO 的官方名称
        if ("jpg".equals(format)) {
            format = "jpeg";
        }
        if (!List.of("png", "jpeg", "bmp", "webp").contains(format)) {
            throw new ApiException("不支持的导出格式：" + requested + "，仅支持 PNG / JPG / BMP / WebP");
        }
        // 运行环境没有 WebP 编码器时回退 PNG（方案 3.7）
        if ("webp".equals(format) && !ImageIO.getImageWritersByFormatName("webp").hasNext()) {
            log.info("当前环境无 WebP writer，导出回退为 PNG");
            return "png";
        }
        return format;
    }

    /**
     * 把图片编码为指定格式的字节。
     *
     * @param image  待编码图片
     * @param format 规范化格式名（见 {@link #resolveFormat}）
     * @return 编码结果（字节 + MIME + 扩展名）
     */
    public Exported encode(BufferedImage image, String format) {
        try {
            return switch (format) {
                case "jpeg" -> new Exported(encodeJpeg(image), "image/jpeg", "jpg");
                case "webp" -> new Exported(encodeByWriter(image, "webp"), "image/webp", "webp");
                case "bmp" -> new Exported(encodePlain(image, "bmp"), "image/bmp", "bmp");
                default -> new Exported(encodePlain(image, "png"), "image/png", "png");
            };
        } catch (IOException e) {
            throw new ApiException("生成结果图片失败: " + e.getMessage(), e);
        }
    }

    /**
     * 编码 JPEG：先铺白底（JPEG 无 alpha 通道），再用 ImageWriteParam 显式设置质量。
     */
    private byte[] encodeJpeg(BufferedImage image) throws IOException {
        BufferedImage flat = image;
        if (image.getColorModel().hasAlpha()) {
            flat = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics2D g = flat.createGraphics();
            try {
                g.setColor(java.awt.Color.WHITE);
                g.fill(new Rectangle(0, 0, image.getWidth(), image.getHeight()));
                g.drawImage(image, 0, 0, null);
            } finally {
                g.dispose();
            }
        }
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        ImageWriter writer = writers.next();
        // 显式指定质量参数：ImageIO.write 默认质量约 0.75 且不可控，文字边缘易糊
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        param.setCompressionQuality((float) Math.min(1.0, Math.max(0.1, properties.getJpegQuality())));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            writer.write(null, new IIOImage(flat, null, null), param);
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    /** 委托给指定格式的 ImageWriter 编码（WebP 等第三方插件路径）。 */
    private byte[] encodeByWriter(BufferedImage image, String format) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName(format);
        if (!writers.hasNext()) {
            // 并发环境下插件可能被卸载，稳妥起见回退 PNG
            return encodePlain(image, "png");
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(stream);
            writer.write(new IIOImage(image, null, null));
        } finally {
            writer.dispose();
        }
        return out.toByteArray();
    }

    /** 无质量参数的简单编码（PNG / BMP）。 */
    private byte[] encodePlain(BufferedImage image, String format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, format, out);
        return out.toByteArray();
    }

    /**
     * 生成下载文件名（方案 S12）：{@code 原图去扩展名-目标语言.新扩展名}。
     *
     * @param originalFilename 原图文件名，如 {@code 详情-5.jpg}
     * @param targetLang       目标语言代码，如 {@code zh-CN}
     * @param extension        新扩展名，如 {@code png}
     * @return 如 {@code 详情-5-zh-CN.png}；文件名中的非法字符替换为下划线
     */
    public String buildFileName(String originalFilename, String targetLang, String extension) {
        String base = originalFilename == null || originalFilename.isBlank()
                ? "translated" : originalFilename;
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        String lang = targetLang == null || targetLang.isBlank() ? "auto" : targetLang;
        String name = base + "-" + lang + "." + extension;
        // Windows / 浏览器下载保留字符兜底
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    /** 从文件名中提取小写扩展名，无扩展名时默认 png。 */
    private String extensionOf(String filename) {
        if (filename == null) {
            return "png";
        }
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            return "png";
        }
        return filename.substring(dot + 1).toLowerCase();
    }
}
