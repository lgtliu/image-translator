# image-translator

Spring Boot 图片文字翻译系统：**OCR 识别 → 机器翻译 → 无损擦除原文 → 中文回填排版**。

面向跨境电商详情图、海报、商品图这类"文字压在复杂背景上"的图片：擦除后背景纹理要接得回去，不能留白雾、色块或字影。

## 技术栈

- Java 27 / Spring Boot 4.2.0 / Maven
- OCR：PP-OCRv6 ONNX 本地推理（`mica-ppocr-core`，零 Paddle 依赖），Tess4J 离线兜底，百度通用 OCR 在线兜底
- 擦除：LaMa ONNX 修复 + 自研 `RefinedEraser` 后处理（原生分辨率滑窗、三路策略、雾校正）
- 翻译：OpenAI 兼容接口（智谱 `glm-4-flash`）+ 术语表 / 内置词典降级
- 版面：块—行—槽位排版引擎，段落 / 表格 / 对齐还原

## 处理流程

1. **入口归一化**：按长边、像素上限降采样，超限直接 413
2. **文字识别**：PP-OCRv6 检测 + 识别，低置信行做 2× 放大 / 直方图均衡 / Otsu 二值化重试，小字区域自适应切块
3. **版面分析**：视觉行合并 → 语义单元 → 块—行—槽位，识别段落、无边框表格、右对齐/居中锚点
4. **文字擦除**：笔画级 mask（极值判据 + 膨胀，照片纹理不参与重绘），按框特征选路：
   - 纯色块 / 胶囊 / 徽章 → 主色簇平面填充
   - 光滑环带背景 → 环带颜色调和
   - 复杂纹理 → LaMa 原生分辨率滑窗修复
5. **擦除后处理**：`InpaintGate` 只评价被修复改动的像素并算残留率，超阈值重擦；`fogBalance` 用归一化卷积目标场做低频雾校正，带字缝基准闸，填充本来就对就不动
6. **翻译**：语言判定 + 术语表建议 + 译文回检（术语缺失、条数不符、跨行重复都有兜底）
7. **中文回填**：字号受原行高封顶、按槽位折行、胶囊内不溢出，按原图格式与质量导出

## 快速开始

前置：JDK 27、Maven 3.9+。

```bash
./mvnw spring-boot:run
```

浏览器打开 `http://localhost:8080`，上传图片即可；异步任务接口在 `/api/jobs`，同步接口在 `/api/translate`。

跑测试：

```bash
mvn -B test
```

离线批量擦除（不启服务，直接出擦除底图）：

```bash
mvn -B dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp "target/classes;$(cat cp.txt)" com.example.demo.tools.RefineBatchCli \
     --src <源图目录> --boxes <框定义.json> --out <输出目录>
```

## 需要自行准备的文件

仓库里不含以下内容，缺了会降级或报错：

| 文件 | 说明 |
| --- | --- |
| `models/lama/lama-manga-dynamic-sim.onnx` | LaMa 修复模型（约 197MB，超出 GitHub 单文件限制，未纳入仓库）。缺失时擦除自动降级为色块覆盖 |
| `src/main/resources/application.properties` 中的密钥 | 仓库版本已清空 `translation.baidu.api-key`、`translation.baidu.secret-key`、`translation.cloud-api-key`，需自行填写 |
| `tessdata/*.traineddata` | Tess4J 兜底语言包，默认关闭该路径（`image-translation.tess-enabled=false`） |

PP-OCRv6 的 tiny 档模型已随仓库提供，开箱可用；如需更高精度可替换为 small/medium 并调整 `image-translation.ppocr.*-model-path`。

## 目录结构

```
src/main/java/com/example/demo/
├── config/       配置绑定（OCR / LaMa / refine / layout / translation）
├── controller/   REST 与页面入口
├── inpaint/      RefinedEraser（擦除与后处理）、InpaintGate（残留率评分）
├── layout/       版面分析、槽位排版、文字绘制
├── service/      识别 / 擦除 / 翻译 / 回填主链路与各引擎实现
├── translate/    译文前处理、术语校验、后处理
└── tools/        RefineBatchCli 离线批量擦除
src/main/resources/
├── application.properties   全部参数（含调参注释）
├── models/ppocr-v6/         PP-OCR 模型
└── static/                  前端页面
docs/              算法说明与精度优化记录
```

## 文档

- `docs/图片文字无损擦除-算法说明.md` —— 擦除策略分路、`fogBalance` 设计、被否决方案与边界
- `docs/文字识别精度与排版优化.md`、`docs/文字识别精度与排版优化-第三批.md` —— 识别批次与版面改造记录

## 许可

未声明许可证。
