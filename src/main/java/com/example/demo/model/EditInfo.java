package com.example.demo.model;

import com.example.demo.edit.EditableBlock;

import java.util.List;

/**
 * 可编辑翻译会话的完整快照，随 {@code POST /api/translate} 一起返回。
 *
 * <p>前端的编辑面板直接拿 {@code blocks} 渲染成表单；图片用 {@code baseImage}
 * 展示「擦除后、未写字」的底图，让用户看到自己正在往哪张图上写。</p>
 *
 * @param editId     会话 id，修改译文时提交到 {@code /api/edits/{editId}/render}
 * @param baseImage  底图地址（擦除原文后、未绘制译文的图）
 * @param width      图片宽度（原图坐标）
 * @param height     图片高度
 * @param targetLang 目标语言
 * @param blocks     文本块列表，含坐标、译文、字号、颜色
 */
public record EditInfo(String editId, String baseImage, int width, int height,
                       String targetLang, List<EditableBlock> blocks) {

    /** 紧凑构造器：块列表兜底为空，前端不用判 null。 */
    public EditInfo {
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
    }
}
