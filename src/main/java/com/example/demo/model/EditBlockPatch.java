package com.example.demo.model;

/**
 * 单个文本块的修改补丁（{@code POST /api/edits/{editId}/render} 的请求元素）。
 *
 * <p>三个字段都是可选的：只传 {@code text} 就是改词，只传 {@code fontSize}
 * 就是调字号，都不传则该块保持原样。坐标不在这里改——重排会让文字漂到别人的框里。</p>
 *
 * @param id       块标识，回指返回体里的 {@code blocks[].id}
 * @param text     新译文；null 表示不修改
 * @param fontSize 新字号；null 表示不修改
 * @param visible  是否绘制；null 表示不修改
 */
public record EditBlockPatch(String id, String text, Float fontSize, Boolean visible) {
}
