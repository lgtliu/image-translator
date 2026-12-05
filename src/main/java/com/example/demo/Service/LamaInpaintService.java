package com.example.demo.service;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxTensorLike;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;
import com.example.demo.config.LamaProperties;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于 LaMa ONNX 的文字擦除服务。
 *
 * <p><b>模型接口（通过 ONNX Runtime 自省确认）：</b></p>
 * <ul>
 *   <li>输入 {@code image}: float32 [1,3,H,W]，RGB，像素值 0~1；</li>
 *   <li>输入 {@code mask}:  float32 [1,1,H,W]，0=保留原像素，1=需要修复；</li>
 *   <li>输出 {@code inpainted}: float32 [1,3,H,W]，像素值 0~1。</li>
 * </ul>
 *
 * <p><b>处理流程：</b>把待擦除的文本框渲染成 mask → 原图与 mask 一起缩放到
 * 最大边不超过 maxSide 的尺寸（LaMa 对大图耗时显著增加）→ ONNX 推理 →
 * 输出缩放回原尺寸 → 用修复后的像素替换文本框区域。</p>
 *
 * <p>模型未找到或加载失败时标记不可用，由 {@link ImageRenderService}
 * 回退到原来的色块覆盖方案，保证翻译流程不中断。</p>
 */
@Service
public class LamaInpaintService {

    private static final Logger log = LoggerFactory.getLogger(LamaInpaintService.class);

    private final LamaProperties properties;
    private volatile OrtEnvironment env;
    private volatile OrtSession session;
    private volatile boolean available = false;
    /** 是否已尝试过加载（懒加载只尝试一次，失败后不再重复，避免反复分配原生内存）。 */
    private volatile boolean loadAttempted = false;

    public LamaInpaintService(LamaProperties properties) {
        this.properties = properties;
    }

    /**
     * 启动钩子：按 {@code lama.preload} 决定是否立即加载模型（内存优化 P2-3）。
     *
     * <p>默认懒加载：首次擦除（不再区分背景复杂度）时加载 197MB 模型；
     * 若在启动阶段就预加载，纯色/简单背景场景也会常驻 RSS 200MB+。懒加载后首次
     * 擦除请求会多 20~30 秒（一次性），生产环境可配置 {@code preload=true} 或
     * 启动后异步 warmup 折中。</p>
     */
    @PostConstruct
    public void init() {
        if (!properties.isEnabled()) {
            log.info("LaMa 文字擦除已在配置中关闭");
            return;
        }
        if (properties.isPreload()) {
            loadModel();
        } else {
            log.info("LaMa 模型延迟加载：首次擦除时加载（约 20~30 秒）");
        }
    }

    /** 确保模型已尝试加载（懒加载入口，进程内只尝试一次）。 */
    private void ensureLoaded() {
        if (loadAttempted) {
            return;
        }
        synchronized (this) {
            if (!loadAttempted) {
                loadAttempted = true;
                loadModel();
            }
        }
    }

    /** 加载 ONNX 模型。失败只标记不可用，不影响调用方降级到色块覆盖。 */
    private void loadModel() {
        try {
            Path modelPath = resolveModelPath(properties.getModelPath());
            if (modelPath == null || !Files.exists(modelPath)) {
                log.warn("LaMa 模型不存在：{}，将使用色块覆盖方案", properties.getModelPath());
                return;
            }

            this.env = OrtEnvironment.getEnvironment();
            OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            // P1-4：限制 ONNX 线程，避免 2 并发下互相抢核；0 时按 min(8, cores/2) 自动推断
            int threads = properties.getIntraOpNumThreads();
            if (threads <= 0) {
                threads = Math.max(1, Math.min(8, Runtime.getRuntime().availableProcessors() / 2));
            }
            opts.setIntraOpNumThreads(threads);
            log.info("LaMa ONNX 线程数：{}", threads);
            this.session = env.createSession(modelPath.toString(), opts);

            // 用自省结果校验接口，避免模型版本不匹配时推理阶段才报错
            Map<String, NodeInfo> inputs = session.getInputInfo();
            if (!inputs.containsKey("image") || !inputs.containsKey("mask")) {
                log.warn("LaMa 模型输入不符合预期（image/mask），将使用色块覆盖方案：{}", inputs.keySet());
                this.session.close();
                this.session = null;
                return;
            }
            this.available = true;
            log.info("LaMa ONNX 模型加载成功：{}（{} MB）", modelPath,
                    Files.size(modelPath) / 1024 / 1024);
        } catch (Throwable e) {
            // ONNX 原生库加载失败可能是 Error，用 Throwable 捕获
            log.warn("LaMa 模型加载失败，将使用色块覆盖方案：{}", e.getMessage());
            this.available = false;
        }
    }

    /**
     * 是否可用。懒加载模式下首次调用会触发模型加载（同步，约 20~30 秒）。
     *
     * @return true 表示模型已加载，可以进行修复推理
     */
    public boolean isAvailable() {
        ensureLoaded();
        return available && session != null;
    }

    /**
     * 用 LaMa 擦除图片中指定的矩形区域（默认膨胀参数）。
     *
     * @param source 原图
     * @param boxes  需要擦除的文本框（坐标基于原图）
     * @return 修复后的图片（尺寸与原图一致）；失败时抛异常由调用方降级
     */
    public BufferedImage inpaint(BufferedImage source, List<Rectangle> boxes) {
        return inpaint(source, boxes, 0);
    }

    /**
     * 用 LaMa 擦除图片中指定的矩形区域（方案 3.2 二次修复入口）。
     *
     * @param source        原图
     * @param boxes         需要擦除的文本框（坐标基于原图）
     * @param extraDilation 额外膨胀像素：二次修复时把 mask 半径加大以覆盖残留边缘
     * @return 修复后的图片（尺寸与原图一致）；失败时抛异常由调用方降级
     */
    public BufferedImage inpaint(BufferedImage source, List<Rectangle> boxes, int extraDilation) {
        if (!isAvailable() || boxes == null || boxes.isEmpty()) {
            throw new IllegalStateException("LaMa 引擎不可用或没有擦除区域");
        }
        try {
            int w = source.getWidth();
            int h = source.getHeight();
            /*
             * P1-4 固定推理桶：动态 H/W 会让 ORT 的 arena 和 memory pattern
             * 随每次新 shape 重新规划，原生内存阶梯式上涨（RSS 只涨不落的常见原因）。
             * 收敛到 3 个桶（长边/短边 = maxSide 与 maxSide×3/4），arena 形状恒定。
             */
            int longSide = Math.max(256, properties.getMaxSide());
            int shortSide = Math.max(256, (longSide / 4) * 3);
            float aspect = (float) w / h;
            int bucketW;
            int bucketH;
            if (aspect > 1.2f) {
                bucketW = longSide;
                bucketH = shortSide;
            } else if (aspect < 1f / 1.2f) {
                bucketW = shortSide;
                bucketH = longSide;
            } else {
                bucketW = longSide;
                bucketH = longSide;
            }
            // 等比缩放放进桶内（不放大原图），剩余区域补边（P1-4：不足补边）
            float scale = Math.min(1f, Math.min((float) bucketW / w, (float) bucketH / h));
            int rw = alignTo8(Math.max(8, (int) Math.round(w * scale)));
            int rh = alignTo8(Math.max(8, (int) Math.round(h * scale)));
            // 用对齐后的实际比例，保证 mask 坐标映射准确
            scale = Math.min((float) rw / w, (float) rh / h);

            /*
             * 画布固定为桶尺寸：图像绘制在左上角，右侧/底部不足处补边。
             * 补边区域 mask 恒为 0，合成时不会进入输出。
             */
            BufferedImage canvas = new BufferedImage(bucketW, bucketH, BufferedImage.TYPE_INT_RGB);
            java.awt.Graphics2D cg = canvas.createGraphics();
            try {
                cg.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
                        java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                cg.drawImage(source, 0, 0, rw, rh, null);
            } finally {
                cg.dispose();
            }
            float[] imageData = toNchf(canvas);           // [1,3,bh,bw]，0~1，池化复用
            /*
             * 方案 3.2（P0-01）：门禁开启时在推理分辨率上直接建 mask（局部底色 +
             * 自适应阈值 + 尺度相关膨胀），避免「原图建细 mask 再下采样」丢细笔画；
             * 关闭时保持旧行为语义（按推理尺度逐像素判断笔画 + 1px 膨胀）。
             */
            /*
             * 两种模式统一使用 buildMask 口径：经真实图片验证，按原图坐标采样
             * 的「全局中位底色 + 28 灰阶阈值 + 1px 膨胀」比推理分辨率上的
             * 局部对比度口径更干净（后者会让 LaMa 生成黑色补丁）。
             * gate 开关只影响「擦除后的验收/择优/告警」流程（见 InpaintGate），
             * 不再改变 mask 的生成方式。
             */
            float[] maskData = buildMask(source, bucketW, bucketH, boxes, scale, extraDilation);

            long[] imageShape = {1, 3, bucketH, bucketW};
            long[] maskShape = {1, 1, bucketH, bucketW};
            Map<String, OnnxTensorLike> inputs = new LinkedHashMap<>();
            try (OnnxTensor imageTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(imageData), imageShape);
                 OnnxTensor maskTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(maskData), maskShape)) {
                inputs.put("image", imageTensor);
                inputs.put("mask", maskTensor);
                try (OrtSession.Result result = session.run(inputs)) {
                    float[][][][] out = (float[][][][]) result.get(0).getValue();
                    return composeResult(source, out, maskData, bucketW, bucketH, scale);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("LaMa 推理失败：" + e.getMessage(), e);
        }
    }

    /**
     * 原生分辨率窗口推理（无损擦除通道）。
     *
     * <p>与 {@link #inpaint} 的差别在于「不缩放」：整图缩放到 1024 桶再双线性放大回来，
     * 会让擦除区始终带着重采样留下的轻微模糊；这里直接把原图裁切窗（512×512）
     * 送进同一个动态模型，输出 1:1 贴回，擦除区的清晰度与周边完全一致。</p>
     *
     * @param window 原图裁切窗（宽高需为 8 的倍数，建议 512×512）
     * @param mask01 与窗口同尺寸的掩膜，1 表示待修补
     * @return 模型输出的窗口图（0~255 RGB），尺寸与入参一致
     */
    public BufferedImage inpaintWindowNative(BufferedImage window, float[] mask01) {
        if (!isAvailable() || window == null) {
            throw new IllegalStateException("LaMa 引擎不可用");
        }
        int w = window.getWidth();
        int h = window.getHeight();
        if (mask01.length != w * h) {
            throw new IllegalArgumentException("mask 尺寸与窗口不一致：" + mask01.length + " vs " + (w * h));
        }
        float[] image = toNchf(window);
        try (OnnxTensor imageTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(image),
                new long[]{1, 3, h, w});
             OnnxTensor maskTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(mask01),
                     new long[]{1, 1, h, w});
             OrtSession.Result result = session.run(Map.of("image", imageTensor, "mask", maskTensor))) {
            float[][][][] out = (float[][][][]) result.get(0).getValue();
            BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
            int[] row = new int[w];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int r = clampByte(out[0][0][y][x]);
                    int g = clampByte(out[0][1][y][x]);
                    int b = clampByte(out[0][2][y][x]);
                    row[x] = (r << 16) | (g << 8) | b;
                }
                img.setRGB(0, y, w, 1, row, 0, w);
            }
            return img;
        } catch (Exception e) {
            throw new IllegalStateException("LaMa 窗口推理失败：" + e.getMessage(), e);
        }
    }

    /**
     *
     * <p>旧实现里有三张全图：{@code inpaintedScaled}、双线性放大后的
     * {@code inpaintedFull}、{@code maskFull} 包装的 mask 图，再加上输出
     * {@code composed}。现在改为在写输出的循环里直接对 LaMa 输出与 mask
     * 数组做双线性采样，全程只分配一张输出图。</p>
     *
     * @param source  原图
     * @param out     LaMa 输出 [1,3,H,W]（桶尺寸），0~1
     * @param mask    mask 数组（桶尺寸），1 表示需要修复
     * @param bucketW 桶宽度（推理网格宽）
     * @param scale   缩放比例（推理尺寸 / 原图尺寸）
     * @return 合成后的图片
     */
    private BufferedImage composeResult(BufferedImage source, float[][][][] out,
                                        float[] mask, int bucketW, int bucketH, float scale) {
        int w = source.getWidth();
        int h = source.getHeight();
        // ORT 返回的通道是 [H][W] 二维行结构，按行拷进池化的连续网格再采样（P2-5）
        float[] channelR = flattenPooled(out[0][0], bucketW, bucketH);
        float[] channelG = flattenPooled(out[0][1], bucketW, bucketH);
        float[] channelB = flattenPooled(out[0][2], bucketW, bucketH);
        BufferedImage composed = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        int[] srcRow = new int[w];
        int[] outRow = new int[w];
        for (int y = 0; y < h; y++) {
            float fy = y * scale;
            source.getRGB(0, y, w, 1, srcRow, 0, w);
            for (int x = 0; x < w; x++) {
                float fx = x * scale;
                int srcRgb = srcRow[x];
                // mask 用二值网格的双线性采样：权重即邻域覆盖率，天然形成羽化过渡带
                float weight = bilinearSample(mask, bucketW, fx, fy, true);
                if (weight <= 0f) {
                    outRow[x] = srcRgb;
                    continue;
                }
                int fixR = clampByte(bilinearSample(channelR, bucketW, fx, fy, false));
                int fixG = clampByte(bilinearSample(channelG, bucketW, fx, fy, false));
                int fixB = clampByte(bilinearSample(channelB, bucketW, fx, fy, false));
                if (weight >= 250f / 255f) {
                    outRow[x] = (fixR << 16) | (fixG << 8) | fixB;
                    continue;
                }
                int blend = Math.round(weight * 255f);
                int r = (((srcRgb >> 16) & 0xFF) * (255 - blend) + fixR * blend) / 255;
                int g = (((srcRgb >> 8) & 0xFF) * (255 - blend) + fixG * blend) / 255;
                int b = ((srcRgb & 0xFF) * (255 - blend) + fixB * blend) / 255;
                outRow[x] = (r << 16) | (g << 8) | b;
            }
            composed.setRGB(0, y, w, 1, outRow, 0, w);
        }
        return composed;
    }

    /**
     * 把 ORT 返回的 {@code float[H][W]} 通道按行拷进池化的连续网格
     * （{@code [y * w + x]} 布局），供 {@link #bilinearSample} 采样。
     */
    private float[] flattenPooled(float[][] rows, int w, int h) {
        float[] grid = pool.acquire(w * h);
        for (int y = 0; y < h && y < rows.length; y++) {
            System.arraycopy(rows[y], 0, grid, y * w, Math.min(w, rows[y].length));
        }
        return grid;
    }

    /**
     * 在规则网格上做双线性采样。
     *
     * @param grid    按 {@code [y * w + x]} 排布的网格数据
     * @param gridW   网格宽度
     * @param fx      采样点 x（浮点网格坐标）
     * @param fy      采样点 y
     * @param binary  true 时先把网格值二值化（&ge;1 视为 1）再采样，
     *                用于把 mask 数组还原成与旧实现一致的二值羽化权重
     * @return 采样值（binary 时为 0~1 的覆盖率，否则为原始值）
     */
    private float bilinearSample(float[] grid, int gridW, float fx, float fy, boolean binary) {
        int x0 = Math.min(gridW - 2, Math.max(0, (int) fx));
        float dx = Math.max(0f, Math.min(1f, fx - x0));
        int maxRow = grid.length / gridW - 1;
        int y0 = Math.min(maxRow, Math.max(0, (int) fy));
        int y1 = Math.min(maxRow, y0 + 1);
        float dy = Math.max(0f, Math.min(1f, fy - y0));
        float v00 = valueAt(grid, y0 * gridW + x0, binary);
        float v10 = valueAt(grid, y0 * gridW + x0 + 1, binary);
        float v01 = valueAt(grid, y1 * gridW + x0, binary);
        float v11 = valueAt(grid, y1 * gridW + x0 + 1, binary);
        float top = v00 + (v10 - v00) * dx;
        float bottom = v01 + (v11 - v01) * dx;
        return top + (bottom - top) * dy;
    }

    /** 读取网格值；binary 模式下把 &ge;1 的 mask 值视为 1。 */
    private float valueAt(float[] grid, int index, boolean binary) {
        float v = grid[index];
        if (binary) {
            return v >= 1f ? 1f : 0f;
        }
        return v;
    }

    /**
     * 定长 float 数组池（内存优化 P2-5）。
     *
     * <p>推理桶固定后，{@code float[3HW]} 输入与 {@code float[HW]} mask 的长度恒定，
     * 用 ThreadLocal 复用，省掉每请求约 12MB 的新分配和清零。调用方约定：</p>
     * <ul>
     *   <li>{@code toNchf} 会覆写数组全部元素，无需清零；</li>
     *   <li>mask 数组使用前必须 {@link Arrays#fill}（只写入部分元素）。</li>
     * </ul>
     * <p>注意：同一长度只会返回同一个数组，<b>不得</b>同时持有两个同长度的池化数组
     * （{@link #dilate} 因此保持一次性分配）。</p>
     */
    private static final class FloatArrayPool {
        private final ThreadLocal<Map<Integer, float[]>> cache =
                ThreadLocal.withInitial(HashMap::new);

        float[] acquire(int length) {
            return cache.get().computeIfAbsent(length, len -> new float[len]);
        }
    }

    private final FloatArrayPool pool = new FloatArrayPool();

    /**
     * 把图片转成 LaMa 输入格式的浮点数组 [1,3,H,W]，RGB 通道顺序，值域 0~1。
     *
     * <p>内存优化 P2-1/P2-5：整行批量读取像素（替代每像素 3 次 getRGB），
     * 数组从 {@link FloatArrayPool} 复用。</p>
     */
    private float[] toNchf(BufferedImage image) {
        int w = image.getWidth();
        int h = image.getHeight();
        float[] data = pool.acquire(3 * h * w);
        int plane = h * w;
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            image.getRGB(0, y, w, 1, row, 0, w);
            int base = y * w;
            for (int x = 0; x < w; x++) {
                int rgb = row[x];
                data[base + x] = ((rgb >> 16) & 0xFF) / 255f;          // R
                data[plane + base + x] = ((rgb >> 8) & 0xFF) / 255f;   // G
                data[2 * plane + base + x] = (rgb & 0xFF) / 255f;      // B
            }
        }
        return data;
    }

    /**
     * 根据文本框构造「笔画级」mask（P0-05 残影修复；P1-3 零冗余改造）。
     *
     * <p>原实现把整个文本框涂成 mask，LaMa 会把整块区域重绘成平滑纹理——
     * 木纹、渐变、布纹因此被填成单一颜色，形成肉眼可见的矩形补丁。</p>
     *
     * <p>现在改为：以框内中位灰度为底色估计，只把与底色差异明显的像素
     * （即文字笔画及其抗锯齿边缘）标记为待修复，再向外膨胀 1~2 像素覆盖边缘残留。
     * 这样背景纹理大部分像素不参与推理，能被完整保留。
     * 若框内笔画占比过低（低于 3%，可能是浅色字或判据失效），
     * 自动回退为整块 mask，保证不会漏擦。</p>
     *
     * <p>内存优化 P1-3：不再分配 {@code byte[w*h]} 全图墨迹缓冲、全图
     * {@code maskImg} 与下采样中间图，直接按推理网格逐像素映射回原图坐标判断。</p>
     *
     * @param source 原图
     * @param bw     推理网格宽度（桶宽）
     * @param bh     推理网格高度（桶高）
     * @param boxes  文本框列表（原图坐标）
     * @param scale  推理缩放比例
     * @return mask 数组，1 表示需要修复
     */
    private float[] buildMask(BufferedImage source, int bw, int bh,
                              List<Rectangle> boxes, float scale, int extraDilation) {
        float[] mask = pool.acquire(bh * bw);
        Arrays.fill(mask, 0f);
        int w = source.getWidth();
        int h = source.getHeight();
        int pad = Math.max(0, properties.getMaskPadding());
        for (Rectangle box : boxes) {
            Rectangle area = box.intersection(new Rectangle(0, 0, w, h));
            if (area.isEmpty()) {
                continue;
            }
            int background = medianGray(source, area);
            int x0 = Math.max(0, (int) Math.floor((box.x - pad) * scale));
            int y0 = Math.max(0, (int) Math.floor((box.y - pad) * scale));
            int x1 = Math.min(bw - 1, (int) Math.ceil((box.x + box.width + pad) * scale));
            int y1 = Math.min(bh - 1, (int) Math.ceil((box.y + box.height + pad) * scale));
            long boxPixels = (long) box.width * box.height;
            long inkPixels = 0;
            for (int y = y0; y <= y1; y++) {
                for (int x = x0; x <= x1; x++) {
                    // 推理网格像素映射回原图坐标采样（scale ≤ 1，最近邻足够）
                    int sx = Math.min(w - 1, Math.round(x / scale));
                    int sy = Math.min(h - 1, Math.round(y / scale));
                    // 与底色差异超过 28 灰阶视为笔画；该阈值兼顾浅色字与抗锯齿边缘
                    if (Math.abs(gray(source.getRGB(sx, sy)) - background) >= 28) {
                        mask[y * bw + x] = 1f;
                        inkPixels++;
                    }
                }
            }
            // 笔画占比过低时整块回填，避免漏擦（浅色字、低对比度场景）
            if (inkPixels < 0.03 * boxPixels) {
                for (int y = y0; y <= y1; y++) {
                    for (int x = x0; x <= x1; x++) {
                        mask[y * bw + x] = 1f;
                    }
                }
            }
        }
        // 膨胀：覆盖笔画外侧的抗锯齿像素，避免留下细边
        return dilate(mask, bw, bh, 1 + Math.max(0, extraDilation));
    }

    /**
     * 在推理分辨率上构建 mask（方案 3.2 / S4）。
     *
     * <p><b>已停用：</b>真实图片验证表明，推理分辨率上的局部对比度口径会让 LaMa
     * 生成黑色补丁；现统一走 {@link #buildMask} 的原图坐标口径。本方法保留仅作
     * 方案留档，不再被 {@link #inpaint} 调用。</p>
     *
     * <p>与旧实现的三个关键差异：</p>
     * <ol>
     *   <li><b>推理尺度建 mask</b>：先缩图再取笔画，杜绝 1254→1024 下采样把
     *       1~2 px 细笔画抹掉、抗锯齿边缘覆盖不到的问题；</li>
     *   <li><b>局部底色</b>：15×15 盒式滤波估计每像素背景（积分图 O(n) 实现），
     *       适应渐变与照片背景，替代「框内全局中位灰度」；</li>
     *   <li><b>尺度相关膨胀</b>：radius = max(2, round(dilateRatio × scale))，
     *       覆盖笔画外沿；二次修复时再加 extraDilation。</li>
     * </ol>
     *
     * @param resized       已缩放到推理尺寸的原图
     * @param boxes         文本框列表（原图坐标）
     * @param scale         推理缩放比例（推理尺寸 / 原图尺寸）
     * @param extraDilation 二次修复的额外膨胀像素
     * @return mask 数组，1 表示需要修复
     */
    private float[] buildMaskAtScale(BufferedImage resized, List<Rectangle> boxes,
                                     float scale, int extraDilation) {
        int rw = resized.getWidth();
        int rh = resized.getHeight();
        float[] mask = pool.acquire(rw * rh);
        Arrays.fill(mask, 0f);
        int pad = Math.max(2, Math.round(properties.getMaskPadding() * scale));
        int[][] bg = boxBlurGray(resized, 15);            // 局部背景，非全局中位
        /*
         * 关键修复：膨胀半径收敛到 1px。旧实现 radius = max(2, 3.0×scale)，
         * 在 1254px 原图上 scale≈0.8 时 radius=2~3，配合「整块回填」会把
         * 文字周围的照片纹理一起吞进 mask。LaMa（manga 模型）在大块 mask 上
         * 会生成黑色补丁——这正是 gate 开启时译文图出现黑斑的根因。
         */
        int radius = 1 + Math.max(0, extraDilation);

        for (Rectangle box : boxes) {
            Rectangle r = mapToScale(box, scale, pad).intersection(new Rectangle(0, 0, rw, rh));
            if (r.isEmpty()) {
                continue;
            }
            // 阈值封顶 45：照片高对比区域不再把包装纸圆点、丝带边缘等纹理误判为笔画
            int contrast = localContrast(resized, r);
            int threshold = Math.max(18, Math.min(45, (int) Math.round(contrast * 0.25)));
            int inkPixels = 0;
            for (int y = r.y; y < r.y + r.height; y++) {
                for (int x = r.x; x < r.x + r.width; x++) {
                    int v = gray(resized.getRGB(x, y));
                    if (Math.abs(v - bg[y][x]) < threshold) {
                        continue;
                    }
                    /*
                     * 细笔画判据：文字是 1~3px 的细线，在局部窗口里是亮/暗极端值；
                     * 照片纹理是成片的，局部极值会跟着纹理走，不会被选中。
                     * 这样 mask 只覆盖文字笔画，LaMa 只重绘细线，背景纹理原样保留。
                     */
                    int x0 = Math.max(0, x - 3), x1 = Math.min(rw - 1, x + 3);
                    int y0 = Math.max(0, y - 3), y1 = Math.min(rh - 1, y + 3);
                    int localMin = 255, localMax = 0;
                    for (int yy = y0; yy <= y1; yy++) {
                        for (int xx = x0; xx <= x1; xx++) {
                            int g = gray(resized.getRGB(xx, yy));
                            if (g < localMin) localMin = g;
                            if (g > localMax) localMax = g;
                        }
                    }
                    if (v >= localMax - 10 || v <= localMin + 10) {
                        mask[y * rw + x] = 1f;
                        inkPixels++;
                    }
                }
            }
            /*
             * 只有「平坦背景」（截图、纯色块）才整块回填 mask：这种场景整块覆盖
             * 比细笔画更干净，也不会毁纹理。照片背景绝不整块回填——旧实现无差别
             * 回填是黑斑的主要来源。
             */
            if (inkPixels < 0.03 * r.width * r.height && contrast < 12) {
                for (int y = r.y; y < r.y + r.height; y++) {
                    for (int x = r.x; x < r.x + r.width; x++) {
                        mask[y * rw + x] = 1f;
                    }
                }
            }
        }
        return dilate(mask, rw, rh, radius);
    }

    /**
     * 15×15 盒式滤波估计每像素局部背景灰度（积分图实现，O(w×h)）。
     *
     * @return [h][w] 的背景灰度矩阵
     */
    private int[][] boxBlurGray(BufferedImage image, int size) {
        int w = image.getWidth();
        int h = image.getHeight();
        int radius = size / 2;
        // 积分图：integral[y][x] = sum(gray[0..y-1][0..x-1])，多一圈方便差分
        long[][] integral = new long[h + 1][w + 1];
        for (int y = 1; y <= h; y++) {
            long rowSum = 0;
            for (int x = 1; x <= w; x++) {
                rowSum += gray(image.getRGB(x - 1, y - 1));
                integral[y][x] = integral[y - 1][x] + rowSum;
            }
        }
        int[][] out = new int[h][w];
        for (int y = 0; y < h; y++) {
            int y0 = Math.max(0, y - radius);
            int y1 = Math.min(h - 1, y + radius);
            for (int x = 0; x < w; x++) {
                int x0 = Math.max(0, x - radius);
                int x1 = Math.min(w - 1, x + radius);
                long sum = integral[y1 + 1][x1 + 1] - integral[y0][x1 + 1]
                        - integral[y1 + 1][x0] + integral[y0][x0];
                int count = (y1 - y0 + 1) * (x1 - x0 + 1);
                out[y][x] = (int) (sum / count);
            }
        }
        return out;
    }

    /** 框内灰度最大最小值之差（局部对比度），步长采样控制成本。 */
    private int localContrast(BufferedImage image, Rectangle area) {
        int min = 255;
        int max = 0;
        int step = Math.max(2, Math.min(area.width, area.height) / 24);
        for (int y = area.y; y < area.y + area.height; y += step) {
            for (int x = area.x; x < area.x + area.width; x += step) {
                int g = gray(image.getRGB(x, y));
                min = Math.min(min, g);
                max = Math.max(max, g);
            }
        }
        return max - min;
    }

    /** 原图坐标框映射到推理尺度坐标（含外扩 padding）。 */
    private Rectangle mapToScale(Rectangle box, float scale, int pad) {
        return new Rectangle(
                Math.round((box.x - pad) * scale),
                Math.round((box.y - pad) * scale),
                Math.round((box.width + 2f * pad) * scale),
                Math.round((box.height + 2f * pad) * scale));
    }

    /** 采样框内像素灰度中位数，作为底色估计（对少量笔画像素不敏感）。 */
    private int medianGray(BufferedImage image, Rectangle area) {
        List<Integer> values = new java.util.ArrayList<>();
        int step = Math.max(2, Math.min(area.width, area.height) / 32);
        for (int y = area.y; y < area.y + area.height; y += step) {
            for (int x = area.x; x < area.x + area.width; x += step) {
                values.add(gray(image.getRGB(x, y)));
            }
        }
        if (values.isEmpty()) {
            return 128;
        }
        values.sort(Integer::compareTo);
        return values.get(values.size() / 2);
    }

    private int gray(int rgb) {
        return (int) (0.299 * ((rgb >> 16) & 0xFF) + 0.587 * ((rgb >> 8) & 0xFF) + 0.114 * (rgb & 0xFF));
    }

    /** 对 mask 做方形膨胀，让修复范围略大于笔画本身。 */
    private float[] dilate(float[] mask, int rw, int rh, int radius) {
        float[] out = new float[mask.length];
        for (int y = 0; y < rh; y++) {
            for (int x = 0; x < rw; x++) {
                if (mask[y * rw + x] == 0) {
                    continue;
                }
                int x0 = Math.max(0, x - radius);
                int x1 = Math.min(rw - 1, x + radius);
                int y0 = Math.max(0, y - radius);
                int y1 = Math.min(rh - 1, y + radius);
                for (int yy = y0; yy <= y1; yy++) {
                    for (int xx = x0; xx <= x1; xx++) {
                        out[yy * rw + xx] = 1f;
                    }
                }
            }
        }
        return out;
    }

    /** 把整数向下取整到 8 的倍数（LaMa 动态模型的尺寸对齐要求）。 */
    private int alignTo8(int value) {
        return (value / 8) * 8;
    }

    /** 把 0~1 浮点值转成 0~255 字节并裁剪到合法范围。 */
    private int clampByte(float value) {
        int v = Math.round(value * 255f);
        return Math.max(0, Math.min(255, v));
    }

    /**
     * 解析模型路径：支持 classpath 资源与磁盘绝对路径/相对路径。
     *
     * @param path 配置中的路径
     * @return 磁盘上的实际路径；找不到返回 null
     */
    private Path resolveModelPath(String path) {
        if (path == null || path.isBlank()) return null;
        File file = new File(path);
        if (file.isAbsolute()) {
            return file.toPath();
        }
        // 先按当前工作目录的相对路径找
        Path relative = Paths.get(path).toAbsolutePath().normalize();
        if (Files.exists(relative)) {
            return relative;
        }
        // 再尝试 classpath（适合小模型；197MB 的模型建议放磁盘）
        try {
            File temp = File.createTempFile("lama-model-", ".onnx");
            temp.deleteOnExit();
            try (var in = getClass().getClassLoader().getResourceAsStream(path)) {
                if (in != null) {
                    Files.copy(in, temp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return temp.toPath();
                }
            }
        } catch (Exception ignored) {
            // classpath 中没有就返回 null，由调用方降级
        }
        return relative;
    }
}
