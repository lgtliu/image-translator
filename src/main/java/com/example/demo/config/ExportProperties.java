package com.example.demo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 结果导出配置，对应 {@code image-translation.export.*}（方案 3.7 / 表6）。
 *
 * <p>P1-07：结果图不再固定 PNG，而是按原图格式与质量编码，
 * JPEG 质量默认 0.85，避免「小 JPG 进、大 PNG 出」的体积放大问题。</p>
 */
@Component
@ConfigurationProperties(prefix = "image-translation.export")
public class ExportProperties {

    /** JPEG 编码质量（0~1）。0.85 在体积与文字清晰度之间取平衡。 */
    private double jpegQuality = 0.85;

    public double getJpegQuality() {
        return jpegQuality;
    }

    public void setJpegQuality(double jpegQuality) {
        this.jpegQuality = jpegQuality;
    }
}
