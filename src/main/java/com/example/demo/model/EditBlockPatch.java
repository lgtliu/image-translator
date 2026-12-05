package com.example.demo.model;

/**
 * 单个文本块的修改补丁（{@code POST /api/edits/{editId}/render} 的请求元素）。
 *
 * <p>所有字段都是可选的：只传 {@code text} 就是改词，只传 {@code fontSize}
 * 就是调字号，只传 {@code x}/{@code y} 就是拖拽移动，只传 {@code width}/
 * {@code height}/{@code fontSize} 就是缩放，只传 {@code rotation} 就是旋转，
 * 只传 {@code colorRgb}/{@code align} 就是改颜色/对齐，都不传则该块保持原样。</p>
 *
 * @param id       块标识，回指返回体里的 {@code blocks[].id}
 * @param text     新译文；null 表示不修改
 * @param fontSize 新字号；null 表示不修改
 * @param visible  是否绘制；null 表示不修改
 * @param x        新的文本框左上角横坐标（原图像素）；null 表示不修改，
 *                 服务端会把越界坐标钳制回图内
 * @param y        新的文本框左上角纵坐标（原图像素）；null 表示不修改
 * @param colorRgb 新前景色 {@code 0xRRGGBB}；null 表示不修改
 * @param align    新对齐方式 LEFT/CENTER/RIGHT；null 表示不修改，非法值退回左对齐
 * @param rotation 新旋转角度（度，顺时针为正，绕文本框中心）；null 表示不修改
 * @param width    新框宽（原图像素）；null 表示不修改
 * @param height   新框高（原图像素）；null 表示不修改
 */
public record EditBlockPatch(String id, String text, Float fontSize, Boolean visible,
                             Integer x, Integer y, Integer colorRgb, String align,
                             Float rotation, Integer width, Integer height) {
}
