# rec 训练一键流水线（Windows / PowerShell 7）
# 用法：
#   .\scripts\train-rec.ps1 -Src "E:\素材\详情;E:\素材\主图"          # 全流程：造数据 -> 训练 -> 导出 -> 评估
#   .\scripts\train-rec.ps1 -SkipData                                 # 复用已有 output\rec-train\dataset
#   .\scripts\train-rec.ps1 -SkipData -SkipEval                       # 只训练 + 导出
#
# 前置：项目根存在 .venv-ocr（Python 3.10 + paddlepaddle-gpu + paddle2onnx），
#        且 third_party\PaddleOCR 已克隆（见 docs/OCR模型微调-rec训练说明.md）。

param(
    [string]$Src = "",
    [string]$Out = "",
    [string]$Config = "",
    [switch]$SkipData,
    [switch]$SkipTrain,
    [switch]$SkipEval
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
Set-Location $Root

$Py = Join-Path $Root ".venv-ocr\Scripts\python.exe"
$P2O = Join-Path $Root ".venv-ocr\Scripts\paddle2onnx.exe"
$Pocr = Join-Path $Root "third_party\PaddleOCR"
$DataOut = if ($Out) { $Out } else { Join-Path $Root "output\rec-train" }
$Dataset = Join-Path $DataOut "dataset"
$Cfg = if ($Config) { $Config } else { Join-Path $DataOut "configs\ppocrv6_small_rec_finetune_gpu.yml" }
$Infer = Join-Path $DataOut "inference"
$Onnx = Join-Path $DataOut "rec_finetuned.onnx"
$oldDict = Join-Path $Root "models\ppocr-v6\small\dict.txt.prev"
$oldModel = Join-Path $Root "models\ppocr-v6\small\rec.onnx.prev"

function Step($n, $msg) { Write-Host ""; Write-Host "==== [$n] $msg ====" -ForegroundColor Cyan }
function Assert($cond, $msg) { if (-not $cond) { throw "[FAIL] $msg" } }

if (-not (Test-Path $Py)) { throw "缺少 .venv-ocr，请先按文档创建训练环境" }
if (-not (Test-Path $Pocr)) { throw "缺少 third_party\PaddleOCR，请先 gitee clone" }

# 1. 造数据：PP-OCR 批量识别 -> 按行裁切 -> train.txt
if (-not $SkipData -and $Src) {
    Step 1 "RecDatasetCli 造行裁图"
    $cp = (Get-Content (Join-Path $Root "cp.txt") -Raw).Trim()
    & java -cp "target\classes;$cp" com.example.demo.tools.RecDatasetCli `
        --src $Src --out $DataOut --ocr small --lang ch --height 48
    Assert ($LASTEXITCODE -eq 0) "RecDatasetCli 失败"
}

# 2. 合并多批 + 拆 train/val（低置信进 pending，纯符号丢弃）
Step 2 "构建 dataset"
$batches = "$DataOut;$DataOut-b2"
& $Py (Join-Path $PSScriptRoot "rec_pipeline.py") build --batches $batches --out $Dataset
Assert ($LASTEXITCODE -eq 0) "dataset 构建失败"

# 3. 微调
if (-not $SkipTrain) {
    Step 3 "训练 PP-OCRv6_small_rec"
    Assert (Test-Path $Cfg) "缺少训练配置: $Cfg"
    $env:PYTHONPATH = $Pocr
    Push-Location $Pocr
    try {
        & $Py -u tools\train.py -c $Cfg
        Assert ($LASTEXITCODE -eq 0) "训练失败"
    } finally { Pop-Location }
}

# 4. 导出 inference（PIR 格式）
Step 4 "导出 inference"
$env:PYTHONPATH = $Pocr
Push-Location $Pocr
try {
    & $Py tools\export_model.py -c $Cfg `
        -o Global.pretrained_model="$DataOut\train_out\best_accuracy.pdparams" `
           Global.save_inference_dir="$Infer"
    Assert ($LASTEXITCODE -eq 0) "导出失败"
} finally { Pop-Location }

# 5. 转 ONNX（opset 11，与工程内 rec.onnx 对齐）
Step 5 "paddle2onnx"
& $P2O --model_dir $Infer --model_filename inference.json --params_filename inference.pdiparams `
    --save_file $Onnx --opset_version 11 --enable_onnx_checker True
Assert (Test-Path $Onnx) "ONNX 转换失败"

# 6. 对比评估（旧模型必须有 .prev 备份 + 旧 dict）
if (-not $SkipEval -and (Test-Path $oldModel) -and (Test-Path $oldDict)) {
    Step 6 "新旧模型对比"
    & $Py (Join-Path $PSScriptRoot "rec_pipeline.py") eval `
        --dataset $Dataset --label-file val.txt `
        --old-model $oldModel --old-dict $oldDict `
        --new-model $Onnx --new-dict (Join-Path $Pocr "ppocr\utils\dict\ppocrv6_dict.txt")
}

Write-Host ""
Write-Host "完成。产物:" -ForegroundColor Green
Write-Host "  模型: $Onnx"
Write-Host "  权重: $DataOut\train_out\best_accuracy.pdparams"
Write-Host "  日志: $DataOut\train_out\train.log"
Write-Host ""
Write-Host "上线（会覆盖工程模型，旧文件保留为 .prev）:"
Write-Host "  Copy-Item `"$Onnx`" `"models\ppocr-v6\small\rec.onnx`" -Force"
Write-Host "  Copy-Item `"$Pocr\ppocr\utils\dict\ppocrv6_dict.txt`" `"models\ppocr-v6\small\dict.txt`" -Force"
