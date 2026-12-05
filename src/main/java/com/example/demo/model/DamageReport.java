package com.example.demo.model;

import java.util.List;

/**
 * 成图损伤检测报告（2026-11-29）。
 *
 * <p>擦除/回写完成后，对比「原图」与「擦除底图」，把肉眼可见的损伤固化为结构化结果，
 * 随 {@code /api/translate} 响应返回。检测项：</p>
 * <ul>
 *   <li>{@code residual}：擦除残留，原文字仍能看出来；</li>
 *   <li>{@code patch}：纹理被抹平，出现平涂补丁；</li>
 *   <li>{@code color}：亮度/颜色断层，补丁与周边不衔接；</li>
 *   <li>{@code outside}：擦除改动了文本框以外的像素；</li>
 *   <li>{@code resolution}：成图尺寸与原图不一致。</li>
 * </ul>
 *
 * @param damaged 是否存在需要复核的损伤（任一项严重度达到阈值）
 * @param checked 实际检查的擦除区域数
 * @param score   最高严重度 0~1
 * @param issues  逐项损伤明细
 */
public record DamageReport(boolean damaged, int checked, double score, List<Issue> issues) {

    /**
     * 单项损伤。
     *
     * @param type     机器可读类型：residual / patch / color / outside / resolution
     * @param label    面向用户的中文名称
     * @param x        区域左上角 x（像素）
     * @param y        区域左上角 y（像素）
     * @param width    区域宽度
     * @param height   区域高度
     * @param severity 严重度 0~1
     * @param detail   人读说明（可直接展示）
     */
    public record Issue(String type, String label, int x, int y, int width, int height,
                        double severity, String detail) {
    }

    /** 紧凑构造器：null 兜底，严重度钳制到 0~1。 */
    public DamageReport {
        issues = issues == null ? List.of() : List.copyOf(issues);
        score = Math.max(0, Math.min(1, score));
    }

    /** 无损伤空报告。 */
    public static DamageReport none(int checked) {
        return new DamageReport(false, checked, 0, List.of());
    }

    /** @return 是否存在指定类型的损伤 */
    public boolean has(String type) {
        return issues.stream().anyMatch(issue -> issue.type().equals(type));
    }
}
