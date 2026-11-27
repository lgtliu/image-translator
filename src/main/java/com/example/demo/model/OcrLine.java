package com.example.demo.model;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;

/**
 * OCR 识别结果中的「一行文本」。
 *
 * <p>Tesseract 原生返回的是词级别（word）的识别结果，每个词带有自己的边界框。
 * 但直接把每个词单独送去翻译会丢失语义（例如 "NO PARKING" 被拆成两个词），
 * 因此 {@code Tess4jOcrService} 会把纵坐标相近的词聚合成一行，用本类表示。</p>
 *
 * <p>本类是 OCR 阶段与渲染阶段之间的数据载体：翻译服务读取 {@link #text}，
 * 渲染服务利用 {@link #bounds} 决定在哪里擦除原文、绘制译文。</p>
 */
public class OcrLine {

    /** 整行文本，由同一行内的各个词按横坐标顺序拼接而成（英文用空格连接，中文直接连接）。 */
    private final String text;

    /** 整行的外接矩形，等于行内所有词边界框的并集（union）。渲染时用它确定擦除区域。 */
    private final Rectangle bounds;

    /** 行内每个词各自的边界框，保留下来便于后续做更精细的处理（如逐词对齐）。 */
    private final List<Rectangle> wordBoxes;

    /** 识别置信度（0~1）。PP-OCR 直接给出；Tess4J/百度等未提供时取 1.0。 */
    private final float confidence;

    /**
     * 合并前的原始行（按阅读顺序）。仅当本行由多行合并成的语义单元时非空，
     * 用于渲染阶段还原行结构：每行保持原始框与字号，而不是把整块压成一行。
     * 未合并的行该列表为空。
     */
    private final List<OcrLine> parts;

    /**
     * 版面结构标注（段落 / 换行 / 对齐 / 表格单元格）。
     * 旧构造器一律填 {@link LineStructure#none()}，保持既有行为不变。
     */
    private final LineStructure structure;

    /**
     * 构造一行识别结果（不带置信度，按 1.0 处理）。
     *
     * @param text      拼接后的整行文本
     * @param bounds    整行外接矩形
     * @param wordBoxes 行内各词的边界框列表
     */
    public OcrLine(String text, Rectangle bounds, List<Rectangle> wordBoxes) {
        this(text, bounds, wordBoxes, 1.0f);
    }

    /**
     * 构造一行识别结果。
     *
     * @param text       拼接后的整行文本
     * @param bounds     整行外接矩形
     * @param wordBoxes  行内各词的边界框列表
     * @param confidence 识别置信度（0~1）
     */
    public OcrLine(String text, Rectangle bounds, List<Rectangle> wordBoxes, float confidence) {
        this(text, bounds, wordBoxes, confidence, List.of());
    }

    /**
     * 构造一行识别结果（带合并前的原始行）。
     *
     * @param text       拼接后的整行文本
     * @param bounds     整行外接矩形
     * @param wordBoxes  行内各词的边界框列表
     * @param confidence 识别置信度（0~1）
     * @param parts      合并前的原始行；单行结果传空列表
     */
    public OcrLine(String text, Rectangle bounds, List<Rectangle> wordBoxes, float confidence,
                   List<OcrLine> parts) {
        this(text, bounds, wordBoxes, confidence, parts, LineStructure.none());
    }

    /**
     * 构造一行识别结果（带版面结构标注）。
     *
     * @param text       拼接后的整行文本
     * @param bounds     整行外接矩形
     * @param wordBoxes  行内各词的边界框列表
     * @param confidence 识别置信度（0~1）
     * @param parts      合并前的原始行；单行结果传空列表
     * @param structure  版面结构标注；为空时按未标注处理
     */
    public OcrLine(String text, Rectangle bounds, List<Rectangle> wordBoxes, float confidence,
                   List<OcrLine> parts, LineStructure structure) {
        this.text = text;
        this.bounds = bounds;
        // 防御性拷贝：避免外部后续修改传入的列表影响本对象内部状态
        this.wordBoxes = new ArrayList<>(wordBoxes);
        this.confidence = Math.max(0f, Math.min(1f, confidence));
        this.parts = parts == null ? List.of() : new ArrayList<>(parts);
        this.structure = structure == null ? LineStructure.none() : structure;
    }

    /** 返回携带新版面结构标注的副本（不可变对象，其余字段原样复用）。 */
    public OcrLine withStructure(LineStructure value) {
        return new OcrLine(text, bounds, wordBoxes, confidence, parts, value);
    }

    /**
     * @return 整行文本
     */
    public String getText() {
        return text;
    }

    /**
     * @return 整行外接矩形
     */
    public Rectangle getBounds() {
        return bounds;
    }

    /**
     * @return 行内各词边界框的只读副本；调用方对返回列表的修改不会影响本对象
     */
    public List<Rectangle> getWordBoxes() {
        return wordBoxes;
    }

    /**
     * @return 识别置信度，范围 0~1
     */
    public float getConfidence() {
        return confidence;
    }

    /**
     * @return 合并前的原始行；本行不是合并结果时返回空列表
     */
    public List<OcrLine> getParts() {
        return parts;
    }

    /**
     * @return 版面结构标注；未标注时返回 {@link LineStructure#none()}
     */
    public LineStructure getStructure() {
        return structure;
    }
}
