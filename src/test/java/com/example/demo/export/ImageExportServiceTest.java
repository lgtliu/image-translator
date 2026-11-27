package com.example.demo.export;

import com.example.demo.config.ExportProperties;
import com.example.demo.exception.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Iterator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 结果导出服务单测（方案阶段4，P1-07 / S12）。
 *
 * <p>覆盖三条关键路径：JPEG 铺白底与格式正确、格式解析与 WebP 回退、下载文件名规范。</p>
 */
class ImageExportServiceTest {

    private final ImageExportService service =
            new ImageExportService(new ExportProperties());

    @Test
    @DisplayName("JPEG 编码：带透明的图先铺白底，输出可解码且格式为 JPEG")
    void jpegEncodeFlattensAlpha() throws Exception {
        // 透明背景 + 红色方块：直接编码 JPEG 会得到黑底，必须先铺白底
        BufferedImage source = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = source.createGraphics();
        try {
            g.setColor(Color.RED);
            g.fillRect(2, 2, 4, 4);
        } finally {
            g.dispose();
        }

        ImageExportService.Exported exported = service.encode(source, "jpeg");
        assertEquals("image/jpeg", exported.mimeType());
        assertEquals("jpg", exported.extension());

        // 先用 ImageReader 确认格式（注意：ImageIO.read 会关闭流，故拆开两步）
        byte[] bytes = exported.bytes();
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            Iterator<javax.imageio.ImageReader> readers = ImageIO.getImageReaders(in);
            assertTrue(readers.hasNext());
            assertEquals("JPEG", readers.next().getFormatName());
        }
        BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(bytes));
        assertEquals(8, decoded.getWidth());
        int corner = decoded.getRGB(0, 0) & 0xFFFFFF;
        assertTrue(corner > 0xDDDDDD, "透明区域应铺白底，实际像素 " + Integer.toHexString(corner));
    }

    @Test
    @DisplayName("格式解析：auto 沿用原图扩展名、jpg 归一为 jpeg、无 writer 的 WebP 回退 PNG")
    void resolveFormatRules() {
        assertEquals("jpeg", service.resolveFormat("auto", "详情-5.jpg"));
        assertEquals("jpeg", service.resolveFormat("JPG", "a.png"));
        assertEquals("png", service.resolveFormat("png", "a.jpg"));
        assertEquals("bmp", service.resolveFormat("bmp", "a.jpg"));
        // 无 WebP writer 的环境回退 PNG（标准 JDK 均无内置 WebP 编码器）
        if (!ImageIO.getImageWritersByFormatName("webp").hasNext()) {
            assertEquals("png", service.resolveFormat("webp", "a.jpg"));
        }
        ApiException bad = assertThrows(ApiException.class,
                () -> service.resolveFormat("gif", "a.jpg"));
        assertTrue(bad.getMessage().contains("不支持的导出格式"));
    }

    @Test
    @DisplayName("下载文件名（S12）：原图名-目标语言.新扩展名，非法字符替换")
    void buildFileNameRules() {
        assertEquals("详情-5-zh-CN.png", service.buildFileName("详情-5.jpg", "zh-CN", "png"));
        assertEquals("photo-en.jpg", service.buildFileName("photo.png", "en", "jpg"));
        assertEquals("translated-auto.png", service.buildFileName(null, null, "png"));
        // Windows 保留字符替换为下划线
        String name = service.buildFileName("a<b>:c.png", "zh-CN", "png");
        assertEquals("a_b__c-zh-CN.png", name);
    }
}
