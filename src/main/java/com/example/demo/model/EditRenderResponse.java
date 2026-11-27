package com.example.demo.model;

import com.example.demo.edit.EditableBlock;

import java.util.List;

/**
 * 重绘响应。
 *
 * @param image  新结果图地址，可直接赋给 {@code <img src>} 或下载
 * @param blocks 重绘后的块（字号已回写为实际值），前端据此刷新表单
 */
public record EditRenderResponse(String image, List<EditableBlock> blocks) {

    /** 紧凑构造器：块列表兜底为空。 */
    public EditRenderResponse {
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
    }
}
