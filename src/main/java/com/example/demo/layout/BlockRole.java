package com.example.demo.layout;

/** 块的视觉角色，决定排版策略（方案 2.3）。 */
public enum BlockRole {
    /** 大标题：优先保证语义完整。 */
    TITLE,
    /** 副标题：次级约束。 */
    SUBTITLE,
    /** 标签/胶囊：最小字号略高（9px），保证可读。 */
    LABEL,
    /** 正文：允许省略号兜底。 */
    BODY,
    /** 装饰性文字：可整体跳过。 */
    DECORATION
}
