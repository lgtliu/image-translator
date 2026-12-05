package com.example.demo.model;

/**
 * 返回给前端的「单行翻译明细」。
 *
 * <p>每一条对应 OCR 识别出的一行文字，除了原文和译文，还带上它在原图中的
 * 坐标和尺寸。前端目前主要用它渲染「识别与翻译明细」列表；保留坐标是为了
 * 将来可以在预览图上叠加可交互的标注框（例如点击某行查看/编辑译文）。</p>
 *
 * <p>坐标单位为像素，原点位于图片左上角，与 {@link java.awt.Rectangle} 的约定一致。</p>
 *
 * @param original     识别出的原文
 * @param translated   对应的译文
 * @param x            文本框左上角横坐标
 * @param y            文本框左上角纵坐标
 * @param width        文本框宽度
 * @param height       文本框高度
 * @param confidence   OCR 置信度（0~1），供训练样本按置信度筛选
 * @param ignoredReason 未参与翻译/绘制的原因（noise/photo/noop），正常行为 null
 */
public record TranslatedLine(String original, String translated, int x, int y, int width, int height,
                             float confidence, String ignoredReason) {

    /** 兼容旧调用的 6 参构造器：置信度 0、无忽略原因。 */
    public TranslatedLine(String original, String translated, int x, int y, int width, int height) {
        this(original, translated, x, y, width, height, 0f, null);
    }

    public TranslatedLine {
        if (!Float.isFinite(confidence) || confidence < 0f || confidence > 1f) {
            confidence = 0f;
        }
        if (ignoredReason != null && ignoredReason.isBlank()) {
            ignoredReason = null;
        }
    }
}
