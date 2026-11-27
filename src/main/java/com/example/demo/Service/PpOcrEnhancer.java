package com.example.demo.service;

import com.example.demo.config.PpOcrProperties;
import org.opencv.core.Core;
import org.opencv.core.Mat;
import org.opencv.core.Rect;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 识别阶段的裁剪增强器（第二批精度优化）。
 *
 * <p>PP-OCR 的检测框直接送识别模型时有三个会掉精度的地方，本类在
 * 「裁剪 → 识别」之间补上：</p>
 * <ol>
 *   <li><b>字贴边</b>：DB 框外扩不足时字形上下沿被切掉，识别模型看不到完整笔画。
 *       统一四周复制边框内边距（{@code rec-pad-ratio}），让字完整落在裁剪内；</li>
 *   <li><b>超长行被压扁</b>：rec 输入高度固定 48、最大宽度 3200，宽高比超过
 *       约 66 的行会被压缩到每个字只剩几个像素（长标语、横贯整幅的编号行）。
 *       按宽高比 {@code rec-max-aspect} 在墨迹低谷处切段，逐段识别再按阅读顺序拼接；</li>
 *   <li><b>低对比/反白/小字</b>：一次推理置信度就低，但放大、直方图均衡、
 *       Otsu 二值化（含暗底反色）后往往能认对。重试变体由 {@code retryVariants} 生成，
 *       是否采纳由调用方按分数增益判定。</li>
 * </ol>
 *
 * <p>本类只负责「生成新的 Mat」，输入 Mat 的所有权仍在调用方，所有返回值
 * 都是独立对象，调用方统一 release。</p>
 */
@Component
public class PpOcrEnhancer {

    private static final Logger log = LoggerFactory.getLogger(PpOcrEnhancer.class);
    /** 单段裁剪最多切成的段数，防止极端长条把一次识别拆成几十张小图。 */
    private static final int MAX_PIECES = 8;

    /** 背景灰度低于该值视为暗底（反白字），二值化后需要反色回「亮底暗字」。 */
    private static final int DARK_BACKGROUND = 110;

    private final boolean enabled;
    private final float padRatio;
    private final float maxAspect;

    public PpOcrEnhancer(PpOcrProperties properties) {
        this.enabled = properties.isRecEnhanceEnabled();
        this.padRatio = properties.getRecPadRatio();
        this.maxAspect = properties.getRecMaxAspect();
    }

    /**
     * 生成首轮识别用的裁剪（可能多张：超长行按墨迹低谷切段）。
     *
     * @param crop 检测框裁剪，BGR 三通道
     * @return 送识别模型的裁剪列表，至少 1 张；入参为空时返回空列表
     */
    public List<Mat> prepare(Mat crop) {
        if (crop == null || crop.empty()) {
            return List.of();
        }
        if (!enabled) {
            // 关闭增强时返回独立副本，保持「返回值都由调用方释放」这一约定
            return List.of(crop.clone());
        }
        if (maxAspect > 0 && crop.rows() >= 8
                && crop.cols() > crop.rows() * (double) maxAspect * 1.15) {
            List<Mat> pieces = chunk(crop);
            if (pieces.size() > 1) {
                log.debug("超长行分段识别：{}x{} → {} 段", crop.cols(), crop.rows(), pieces.size());
                return pieces;
            }
            for (Mat piece : pieces) {
                piece.release();
            }
        }
        return List.of(padded(crop));
    }

    /**
     * 低置信重试变体：2× 放大、直方图均衡、Otsu 二值化（暗底自动反色）。
     *
     * <p>变体不做分段——调用方只会对「单段裁剪」重试，超长行已经由
     * {@link #chunk(Mat)} 处理过。</p>
     *
     * @param crop 检测框裁剪
     * @return 3 张独立的增强裁剪，调用方负责释放
     */
    public List<Mat> retryVariants(Mat crop) {
        List<Mat> variants = new ArrayList<>(3);
        if (crop == null || crop.empty()) {
            return variants;
        }
        Mat base = padded(crop);
        Mat gray = new Mat();
        Mat equalized = new Mat();
        Mat binary = new Mat();
        try {
            // 1) 2× 双三次放大：小字号 / 抗锯齿模糊的行放大后笔画更清晰
            Mat upscaled = new Mat();
            Imgproc.resize(base, upscaled, new Size(base.cols() * 2.0, base.rows() * 2.0),
                    0, 0, Imgproc.INTER_CUBIC);
            variants.add(upscaled);

            Imgproc.cvtColor(base, gray, Imgproc.COLOR_BGR2GRAY);

            // 2) 直方图均衡：低对比度（浅灰字、渐变底）的行拉开灰度差
            Imgproc.equalizeHist(gray, equalized);
            Mat equalizedBgr = new Mat();
            Imgproc.cvtColor(equalized, equalizedBgr, Imgproc.COLOR_GRAY2BGR);
            variants.add(equalizedBgr);

            // 3) Otsu 二值化：去掉底纹/纹理干扰；暗底统一反色成「亮底暗字」
            Imgproc.threshold(gray, binary, 0, 255, Imgproc.THRESH_BINARY | Imgproc.THRESH_OTSU);
            if (isDarkBackground(crop)) {
                Core.bitwise_not(binary, binary);
            }
            Mat binaryBgr = new Mat();
            Imgproc.cvtColor(binary, binaryBgr, Imgproc.COLOR_GRAY2BGR);
            variants.add(binaryBgr);

            /*
             * 4) 竖排/倒置文字：CropUtil 只在 h/w ≥ 1.5 时旋转，略高于宽的竖直裁剪
             *    （竖排图章、侧边水印）会原样送识别，读出的是乱码。补两个 90° 方向
             *    的变体，让分数挑出正确朝向。
             */
            if (base.rows() > base.cols() * 1.15) {
                Mat rotatedCw = new Mat();
                Core.rotate(base, rotatedCw, Core.ROTATE_90_CLOCKWISE);
                variants.add(rotatedCw);
                Mat rotatedCcw = new Mat();
                Core.rotate(base, rotatedCcw, Core.ROTATE_90_COUNTERCLOCKWISE);
                variants.add(rotatedCcw);
            }
        } finally {
            gray.release();
            equalized.release();
            binary.release();
            base.release();
        }
        return variants;
    }

    /**
     * 按宽度把超长裁剪切成若干段。
     *
     * <p>切点优先落在「墨迹低谷」：逐列统计水平灰度跳变能量，切点附近取能量最小的一列。
     * 这样只会切在字间空白里，不会把某个字劈成两半。</p>
     *
     * @param crop 完整裁剪
     * @return 各段裁剪（已加内边距）；无法切分时返回单段
     */
    List<Mat> chunk(Mat crop) {
        int rows = crop.rows();
        int cols = crop.cols();
        double maxWidth = rows * (double) maxAspect;
        if (cols <= maxWidth) {
            return List.of(padded(crop));
        }
        int pieces = Math.max(2, Math.min(MAX_PIECES, (int) Math.ceil(cols / maxWidth)));
        int minPiece = Math.max(8, rows * 2);
        int[] cuts = new int[pieces + 1];
        cuts[0] = 0;
        cuts[pieces] = cols;
        double[] energy = columnEnergy(crop);
        for (int k = 1; k < pieces; k++) {
            int ideal = (int) Math.round((double) cols * k / pieces);
            int window = Math.max(rows / 2, cols / (pieces * 10));
            int low = Math.max(cuts[k - 1] + minPiece, ideal - window);
            int high = Math.min(cols - minPiece * (pieces - k), ideal + window);
            if (high <= low) {
                cuts[k] = Math.min(Math.max(ideal, cuts[k - 1] + minPiece), cols - minPiece * (pieces - k));
                continue;
            }
            int best = low;
            double bestEnergy = Double.MAX_VALUE;
            for (int x = low; x <= high; x++) {
                double value = energy[x] + energy[Math.min(x + 1, cols - 1)];
                if (value < bestEnergy) {
                    bestEnergy = value;
                    best = x;
                }
            }
            cuts[k] = Math.max(cuts[k - 1] + minPiece, best);
        }

        List<Mat> parts = new ArrayList<>(pieces);
        for (int k = 0; k < pieces; k++) {
            int from = cuts[k];
            int to = cuts[k + 1];
            if (to - from < 2) {
                continue;
            }
            Mat sub = new Mat(crop, new Rect(from, 0, to - from, rows));
            try {
                parts.add(padded(sub));
            } finally {
                sub.release();
            }
        }
        if (parts.size() <= 1) {
            for (Mat part : parts) {
                part.release();
            }
            return List.of(padded(crop));
        }
        return parts;
    }

    /** 四周复制边框内边距：用边缘像素外延，避免识别模型看到灰边裁断的字形。 */
    Mat padded(Mat crop) {
        int pad = padRatio <= 0 ? 0 : Math.max(2, Math.round(crop.rows() * padRatio));
        if (pad <= 0) {
            return crop.clone();
        }
        Mat out = new Mat();
        Core.copyMakeBorder(crop, out, pad, pad, pad, pad, Core.BORDER_REPLICATE);
        return out;
    }

    /** 逐列统计水平灰度跳变能量，用作「字间空白」的判据。 */
    private double[] columnEnergy(Mat crop) {
        int rows = crop.rows();
        int cols = crop.cols();
        double[] energy = new double[cols];
        int step = Math.max(1, rows / 16);
        byte[] buffer = new byte[cols * 3];
        int previous = -1;
        for (int y = 0; y < rows; y += step) {
            crop.get(y, 0, buffer);
            for (int x = 0; x < cols; x++) {
                int gray = grayOf(buffer[x * 3 + 2], buffer[x * 3 + 1], buffer[x * 3]);
                if (x == 0) {
                    energy[0] += 0;
                } else {
                    energy[x] += Math.abs(gray - previous);
                }
                previous = gray;
            }
        }
        return energy;
    }

    /** 采样裁剪的上下边缘估算底色亮度。 */
    private boolean isDarkBackground(Mat crop) {
        int cols = crop.cols();
        if (cols <= 0) {
            return false;
        }
        byte[] buffer = new byte[cols * 3];
        long sum = 0;
        int count = 0;
        int step = Math.max(1, cols / 64);
        int[] sampleRows = {0, Math.max(0, crop.rows() - 1)};
        for (int y : sampleRows) {
            crop.get(y, 0, buffer);
            for (int x = 0; x < cols; x += step) {
                sum += grayOf(buffer[x * 3 + 2], buffer[x * 3 + 1], buffer[x * 3]);
                count++;
            }
        }
        return count > 0 && sum / count < DARK_BACKGROUND;
    }

    private static int grayOf(int r, int g, int b) {
        return (int) (0.299 * r + 0.587 * g + 0.114 * b);
    }

    // ==================== 分段文本拼接（纯函数，便于单测） ====================

    /**
     * 把分段识别出的文本按阅读顺序拼回一行。
     *
     * <p>CTC 解码本身会吞空格，所以段与段之间是否补空格只能靠边界字符判断：
     * 任一侧是拉丁字母/数字就补一个空格，纯中文直接相连。</p>
     *
     * @param texts 各段识别结果
     * @return 拼接后的一行文本
     */
    public static String joinChunkTexts(List<String> texts) {
        StringBuilder builder = new StringBuilder();
        if (texts == null) {
            return "";
        }
        for (String raw : texts) {
            String text = raw == null ? "" : raw.trim();
            if (text.isEmpty()) {
                continue;
            }
            if (!builder.isEmpty() && needsSpace(builder.charAt(builder.length() - 1), text.charAt(0))) {
                builder.append(' ');
            }
            builder.append(text);
        }
        return builder.toString();
    }

    /**
     * 两个相邻字符之间是否需要补空格。
     *
     * <p>只按「字母」判断：字母与任何字符相邻都补空格；数字与数字之间不补，
     * 避免把一条长编号（订单号、证书号）从中间劈开成两段。</p>
     */
    static boolean needsSpace(char left, char right) {
        return isLetter(left) || isLetter(right);
    }

    /**
     * 重试候选是否保留了原文的"硬信息"：数字与 CJK 字符。
     *
     * <p>二值化/放大会让模型对某些字更确信，但也可能把证书编号里的 0 读成 O、
     * 把姓名里的汉字换成另一个常见字。分数增益只说明"模型更自信"，不能替代
     * 这类结构校验；任一类硬字符变少就不采纳候选。</p>
     *
     * @param original  首轮识别文本
     * @param candidate 重试候选文本
     * @return true 表示候选没有丢失数字/CJK 字符
     */
    public static boolean preservesStructure(String original, String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        return countHardChars(candidate, true) >= countHardChars(original, true)
                && countHardChars(candidate, false) >= countHardChars(original, false);
    }

    private static int countHardChars(String text, boolean digits) {
        if (text == null) {
            return 0;
        }
        int count = 0;
        for (char ch : text.toCharArray()) {
            if (digits ? Character.isDigit(ch) : (ch >= 0x2E80 && ch <= 0x9FFF)) {
                count++;
            }
        }
        return count;
    }

    private static boolean isLetter(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
    }
}
