package com.example.demo.service;

import com.example.demo.model.OcrDetection;
import com.example.demo.model.OcrLine;

import java.awt.image.BufferedImage;
import java.util.List;

/**
 * OCR（光学字符识别）服务的抽象接口。
 *
 * <p>把「识别能力」定义成接口而不是直接用具体类，是依赖倒置原则的体现：
 * 上层的主流程 {@code ImageTranslationPipeline} 只依赖这个接口，
 * 未来若要换成 PaddleOCR、云端 OCR 或其他引擎，只需新增一个实现类并替换 Bean，
 * 主流程代码完全不用改。</p>
 */
public interface OcrService {

    /**
     * 识别图片中的文本行及其位置。
     *
     * <p>返回的每一行都带有外接矩形，供后续渲染阶段定位译文的绘制位置。</p>
     *
     * @param image 原图（BufferedImage，通常是 RGB 格式）
     * @param lang  Tesseract 语言代码，如 {@code eng}、{@code chi_sim}、
     *             {@code eng+chi_sim}（多语言用加号连接）
     * @return 按从上到下、从左到右排列的文本行列表；未识别到文字时返回空列表
     * @throws com.example.demo.exception.ApiException 当语言不受支持或模型文件缺失时抛出
     */
    List<OcrLine> recognize(BufferedImage image, String lang);

    /** P2-2：带照片区跳过计数的识别入口；默认实现写 0，保持旧实现兼容。 */
    default List<OcrLine> recognize(BufferedImage image, String lang, int[] photoSkippedOut) {
        if (photoSkippedOut != null && photoSkippedOut.length > 0) {
            photoSkippedOut[0] = 0;
        }
        return recognize(image, lang);
    }

    /**
     * 自动检测图片中文字的语言，并完成识别。
     *
     * <p>实现思路：对所有「已安装」的单一语言模型分别试跑一次 OCR，
     * 依据识别出的有效字符数、平均置信度和字符类型匹配度综合打分，
     * 选取得分最高的语言作为源语言。胜出语言对应的识别结果会被直接复用，
     * 避免主流程再重复识别一次。</p>
     *
     * <p>注意：只能从已安装模型的语言里挑选。若只装了英文模型，
     * 检测结果必然是 eng；要识别中文需先放入 chi_sim.traineddata。</p>
     *
     * @param image 原图
     * @return 检测到的语言代码 + 该语言下的识别结果
     */
    OcrDetection detectLanguage(BufferedImage image);

    /** P2-2：带照片区跳过计数的自动检测；默认实现写 0。 */
    default OcrDetection detectLanguage(BufferedImage image, int[] photoSkippedOut) {
        if (photoSkippedOut != null && photoSkippedOut.length > 0) {
            photoSkippedOut[0] = 0;
        }
        return detectLanguage(image);
    }

    /**
     * 查询当前环境实际可用的 Tesseract 语言代码。
     *
     * <p>实现方式是检查 tessdata 目录下是否存在对应的 {@code *.traineddata} 文件，
     * 而不是返回一份写死的列表。前端的「源语言」下拉框据此动态生成选项，
     * 因此用户只要把中文模型文件放进去，刷新页面即可使用中文识别。</p>
     *
     * @return 可用语言代码列表，如 {@code ["eng"]} 或 {@code ["eng", "chi_sim", "eng+chi_sim"]}
     */
    List<String> availableLanguages();
}
