# OCR 文字识别模型微调 —— PP-OCRv6_small_rec

本文记录 2026-11-28 这次实际跑通的 rec 微调：从电商素材造训练集，到 PaddleOCR 训练、导出 ONNX、替换工程模型的完整链路，含踩过的坑与实测数值。

## 1. 结论先说

- 训练集来自 11 个商品、2067 张行裁图，清洗后有效标签 1743 条（train 1568 / val 175）。
- 在 RTX 3050 Laptop 4G 上 25 epoch 跑完约 8 分钟，val best acc 0.850（第 21 epoch）。
- 导出的 `rec.onnx` 20.2MB，输入输出与工程原模型完全一致（`x[N,3,48,W]` → `[N,T,18710]`，opset 11），替换后无需改 Java 代码。
- 与官方原版在同一验证集上对比：整行完全命中 0.600 → 0.623，字符错误率 CER 都是 0.2442。**提升有限，瓶颈在标签质量，不在模型。**

## 2. 为什么提升有限

训练标签本身是旧模型（官方 rec）自动识别的结果，属于弱监督：

| 噪声类型 | 数量 | 后果 |
| --- | --- | --- |
| 两行被 OCR 合并成一条（如 `2.4G 强信号 一键稳定控制`，裁图里其实是两行） | 约 37/623，6% | 模型学不会，因为图像里没有那一行的字 |
| 低置信（<0.9） | 296 条 | 已剔除，没进训练 |
| 纯符号 / 单字符碎片 | 28 条 | 已丢弃 |

模型能学到的上限就是这些标签的准确率。这也解释了为什么 CER 完全没动：字形层面的错误在两版模型里是同一种分布。

想让准确率真正上台阶，得先清标签（人工过一遍合并行 / 数字碎片），再补 500–800 对高质量真值，而不是继续加 epoch。

## 3. 训练环境

训练环境与工程解耦，放在项目根的 `.venv-ocr`（**已 gitignore，不入仓库**）。

```powershell
# Python 3.10（本机 C:\Users\<user>\AppData\Local\Programs\Python\Python310\python.exe）
python -m venv .venv-ocr

# 训练（GPU，cu118）：先卸 CPU 版，再装 GPU 版
.\.venv-ocr\Scripts\python.exe -m pip uninstall -y paddlepaddle
.\.venv-ocr\Scripts\python.exe -m pip install "paddlepaddle-gpu==3.0.0" -i https://www.paddlepaddle.org.cn/packages/stable/cu118/

# 训练框架依赖
.\.venv-ocr\Scripts\python.exe -m pip install -r third_party\PaddleOCR\requirements.txt -i https://pypi.tuna.tsinghua.edu.cn/simple
```

PaddleOCR 源码用 gitee 克隆（github 的 pack 下载会卡在 0MB）：

```powershell
git clone --depth 1 https://gitee.com/paddlepaddle/PaddleOCR.git third_party\PaddleOCR
```

`third_party\` 同样已 gitignore。需要的只是其中的 `tools/train.py`、`tools/export_model.py`、`ppocr/`、`configs/`。

### 导出阶段的版本坑（重要）

`paddlepaddle 3.0.0` + Windows + 最新 `paddle2onnx` 会被库里硬编码拒绝：

```python
# paddle2onnx/__init__.py 原逻辑
if sys.platform == "win32" and (... or paddle_version == "3.0.0"):
    raise ValueError("The paddlepaddle version should not be less than 3.0.0.dev20250426")
```

而且就算去掉断言，DLL 也加载失败（`paddle2onnx_cpp2py_export` 找不到指定程序），因为官方 3.0.0 Windows 包缺 paddle2onnx 依赖的符号。

**已验证可行的做法**：训练用 GPU 版 3.0.0，训练完切到 CPU 版 3.1.1 再导出转换。

```powershell
.\.venv-ocr\Scripts\python.exe -m pip uninstall -y paddlepaddle-gpu
.\.venv-ocr\Scripts\python.exe -m pip install "paddlepaddle==3.1.1" -i https://pypi.tuna.tsinghua.edu.cn/simple
.\.venv-ocr\Scripts\python.exe -m pip install -U paddle2onnx -i https://pypi.tuna.tsinghua.edu.cn/simple
```

权重文件在 3.0 → 3.1 之间可直接加载，不受影响。下次再训练时把 GPU 版装回来即可。

## 4. 数据从哪来

`tools/RecDatasetCli`（`src/main/java/com/example/demo/tools/RecDatasetCli.java`）负责把整图变成 rec 训练样本：

```powershell
$cp = (Get-Content cp.txt -Raw).Trim()
java -cp "target\classes;$cp" com.example.demo.tools.RecDatasetCli `
  --src "E:\资料信息\电商商品资料\抖音\xxx;E:\资料信息\电商商品资料\tk\xxx" `
  --out output\rec-train --ocr small --lang ch --height 48
```

- `--src` 支持分号分隔多目录、递归遍历 `主图` / `详情`。
- 每行 OCR 结果按检测框裁切，等比缩到高 48，双线性；输出 `images/*.jpg` + `train.txt`（`相对路径\t文本`）+ `low.txt`（低置信）+ `overwide.txt`（宽高比 >20）。
- 文件名带商品号前缀（`1688_930368634905-详情-9_L6.jpg`）。**这个前缀是必须的**：只按图名会在不同商品间互相覆盖（第一轮就踩了，758 条标签只落 572 张图）。

第二批 8 个商品单独跑一份 `output\rec-train-b2`，最后合并：

```powershell
.\.venv-ocr\Scripts\python.exe scripts\rec_pipeline.py build `
  --batches "output\rec-train;output\rec-train-b2" --out output\rec-train\dataset
```

合并口径：同名图去重 → 低置信（在 `low.txt` 里）进 `pending.txt` 不训练 → 长度 <2 或纯符号进 `dropped.txt` → 其余按 9:1 拆 train/val（固定种子 20261128，可复现）。

## 5. 训练配置

配置文件 `output/rec-train/configs/ppocrv6_small_rec_finetune_gpu.yml`，源自 PaddleOCR 仓库的 `configs/rec/PP-OCRv6/PP-OCRv6_small_rec.yml`，改动点：

| 项 | 官方默认 | 本次微调 | 原因 |
| --- | --- | --- | --- |
| `use_gpu` | true（8 卡） | true（单卡） | 本机单卡 |
| `distributed` | true | false | 单进程 |
| `epoch_num` | 100 | 25 | 小数据集，100 轮只会过拟合 |
| `learning_rate` | 0.0005 | 0.0002 | 微调保守，防灾难性遗忘 |
| `warmup_epoch` | 5 | 2 | 总轮次短，warmup 要压缩 |
| `batch_size_per_card` | 128 | 32 | 4G 显存，峰值占用 2.7G |
| `num_workers` | 8 | 0（CPU）/ 4（GPU） | Windows 多进程读数据不稳 |
| `pretrained_model` | 官方 URL | 本地 pdparams | 离线可复现 |

架构不动：`PPLCNetV4(small)` + `SVTR_LCNet` + `MultiHead(CTCHead + NRTRHead)`，损失 `MultiLoss`，解码 `CTCLabelDecode`。

```powershell
$env:PYTHONPATH="third_party\PaddleOCR"
cd third_party\PaddleOCR
..\..\.venv-ocr\Scripts\python.exe -u tools\train.py -c ..\..\output\rec-train\configs\ppocrv6_small_rec_finetune_gpu.yml
```

实测吞吐：

| 设备 | 每 iter | 25 epoch 预计 | 实际 |
| --- | --- | --- | --- |
| CPU（10C16T） | 10.5s | 16 小时 | 跑 10 步即放弃 |
| RTX 3050 4G | 0.25s | — | 8 分钟跑完 |

产物在 `output\rec-train\train_out\`：`best_accuracy.pdparams`（best acc 0.850）、`latest.*`、`iter_epoch_5/10/15/20/25`、`train.log`。

## 6. 导出与转 ONNX

```powershell
$env:PYTHONPATH="third_party\PaddleOCR"
cd third_party\PaddleOCR
..\..\.venv-ocr\Scripts\python.exe tools\export_model.py `
  -c ..\..\output\rec-train\configs\ppocrv6_small_rec_finetune_gpu.yml `
  -o Global.pretrained_model=..\..\output\rec-train\train_out\best_accuracy.pdparams `
     Global.save_inference_dir=..\..\output\rec-train\inference

cd ..\..
.\.venv-ocr\Scripts\paddle2onnx.exe --model_dir output\rec-train\inference `
  --model_filename inference.json --params_filename inference.pdiparams `
  --save_file output\rec-train\rec_finetuned.onnx `
  --opset_version 11 --enable_onnx_checker True
```

注意三点：

1. Paddle 3.x 导出的 `best_accuracy` 就在 `train_out\` 根，不在 `best_accuracy\` 子目录里（按 PaddleX 文档写路径会 assert 找不到文件）。
2. 导出物是 PIR 格式（`inference.json` + `inference.pdiparams`），paddle2onnx 1.3.0 不认，必须用 2.x。
3. `--opset_version 11` 是为了和工程里已有 `rec.onnx` 对齐，避免 ONNX Runtime 版本差异带来行为变化。

导出后核对 IO（应完全一致，只有最后一维不同）：

```
in  x            [N, 3, 48, W]
out fetch_name_0 [N, T, 18710]      # 旧模型是 18714
opset 11
```

## 7. 字典必须同步换（最容易踩的坑）

官方预训练权重的分类头是 `(120, 18710)`，即 18708 字符 + 1 blank + 1 空格。而工程原来用的 `models/ppocr-v6/small/dict.txt` 是 18713 行（另一版词典，输出 18714），两者**不通用**。

- 训练时 `character_dict_path` 必须指向 `third_party/PaddleOCR/ppocr/utils/dict/ppocrv6_dict.txt`（18708 行），否则预训练权重加载会 shape mismatch。
- 上线时 `dict.txt` 必须和 `rec.onnx` 一起换，只换一个会导致输出整体错位。
- Java 端解码（`mica-ppocr-core` 的 `CtcLabelDecoder`）是 `["blank"] + dict 每行`，新模型最后那个空格类（index 18709）超出 `chars` 长度会被忽略，等价于丢空格。工程里本来就有 `OcrResultRefiner` 负责重建英文空格（见其 P1-01 注释），实际输出与旧模型表现一致。

上线（旧文件已备份为 `.prev`，可直接回滚）：

```powershell
Copy-Item output\rec-train\rec_finetuned.onnx models\ppocr-v6\small\rec.onnx -Force
Copy-Item third_party\PaddleOCR\ppocr\utils\dict\ppocrv6_dict.txt models\ppocr-v6\small\dict.txt -Force
```

回滚：

```powershell
Copy-Item models\ppocr-v6\small\rec.onnx.prev models\ppocr-v6\small\rec.onnx -Force
Copy-Item models\ppocr-v6\small\dict.txt.prev models\ppocr-v6\small\dict.txt -Force
```

### 7.1 启动自检（已内置到 PpOcrService）

为了防止只换一半文件，`PpOcrService#init()` 在引擎创建后加了一次元信息校验：用 ONNX Runtime 读 rec 模型输出的最后一维，与字典有效行数比对，两种合法配对是 `dict+1`（空格在字典内）和 `dict+2`（空格末尾追加）。不匹配只告警、不阻断启动——识别仍可用，但日志会明确提示"结果会整体错位"。

启动日志实际输出（8082 实例）：

```
本地 PP-OCR 引擎初始化成功（small 档，线程数 2）
rec 模型自检通过：输出类别 18710 = 字典 18708 行 + blank + 空格（空格类在解码时丢弃，由结果整理器重建）
```

档位描述由模型路径推断（`tiny/small/medium` 目录），不再写死"tiny 模型"的日志文案。

## 8. 验证

同一验证集（175 张，9:1 拆出的独立集）对比：

```powershell
.\.venv-ocr\Scripts\python.exe scripts\rec_pipeline.py eval `
  --dataset output\rec-train\dataset --label-file val.txt `
  --old-model models\ppocr-v6\small\rec.onnx.prev --old-dict models\ppocr-v6\small\dict.txt.prev `
  --new-model output\rec-train\rec_finetuned.onnx `
  --new-dict third_party\PaddleOCR\ppocr\utils\dict\ppocrv6_dict.txt
```

```
[eval] old          vocab=18714 n=175 exact=0.600 cer=0.2442
[eval] new          vocab=18710 n=175 exact=0.623 cer=0.2442
```

替换后另做了一次端到端冒烟：用 `RecDatasetCli` 对 12 张详情图跑识别，输出 230 条，文本正常（`温馨提示`、`高清 4K 摄像头` 等整行一致），无越界异常。

再走一次完整的图片翻译链路（临时实例 `--server.port=8082`，避免占用正式 8080）：

```powershell
POST http://localhost:8082/api/translate  (multipart: image=详情-5.jpg, sourceLang=auto, targetLang=en)
```

识别 10 行，翻译回填正常：

| 原图文字 | 译文 |
| --- | --- |
| 带屏 遥控器 | Screen / Remote Control |
| 无需手机 | No Phone Needed |
| 双摄像头 | Dual Camera |
| 一键操控 | One-Touch Operation |
| 光流定位悬停 | Optical Flow Hovering |

耗时：LAYOUT 2363ms / TRANSLATE 2120ms / RENDER 14430ms，`engine=cloud-model`，可编辑会话正常返回（6 个文本块，含字号与颜色）。结果图存 `output/rec-train/e2e-详情-5-翻译.png`。

`mvn -B test` 133 通过 / 0 失败 / 2 skipped。

## 9. 一键流水线

`scripts/train-rec.ps1` 把上面的步骤串起来：

```powershell
# 从素材目录开始，全流程
.\scripts\train-rec.ps1 -Src "E:\资料信息\电商商品资料\抖音\xxx;E:\资料信息\电商商品资料\tk\xxx"

# 数据已经有了，只重训 + 导出 + 评估
.\scripts\train-rec.ps1 -SkipData

# 只重训（配置改完想快速看曲线）
.\scripts\train-rec.ps1 -SkipData -SkipEval
```

脚本最后会打印上线与回滚命令，不会自动覆盖工程模型——替换模型这一步留给人确认。

## 10. 下一步

按收益排序：

1. **清标签**（收益最大）：把 362 条 pending/dropped 和 37 条合并行人工过一遍，或改用"检测框本身就单行"的图重新生成标签。
2. **补真值**：新增 500–800 对人工标注（优先英文短语、数字规格、竖排小字这些现有模型错的类型）。
3. **调训练**：数据变干净后 epoch 提到 40、`RecConAug` 的 prob 降到 0.2、把 `max_text_length` 从 25 提到 32（当前有长标题被截断）。
4. **不要做的事**：在噪声标签上继续加 epoch；用 4G 显存去训 `PP-OCRv6_medium_rec`（显存放不下，且 current val 只有 175 张，评估噪声比提升还大）。
