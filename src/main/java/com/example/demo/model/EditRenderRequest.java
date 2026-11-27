package com.example.demo.model;

import java.util.List;

/**
 * 重绘请求：一次提交若干块补丁，服务端在擦除后的底图上整体重画。
 *
 * @param blocks 补丁列表；为空时按会话里现有的块原样重绘
 */
public record EditRenderRequest(List<EditBlockPatch> blocks) {

    /** 紧凑构造器：空请求不报错，按「无修改」处理。 */
    public EditRenderRequest {
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
    }
}
