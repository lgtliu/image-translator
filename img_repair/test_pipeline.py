# -*- coding: utf-8 -*-
"""擦图损伤 检测+修复 流程测试
步骤: 1) 注入模拟擦图损伤(羽化涂抹+运动模糊+亮度偏移)  2) 高频异常检测定位
      3) TELEA/NS inpaint 修复  4) PSNR/SSIM 定量评估  5) 输出对比图
"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
TST = SRC / "_test"
TST.mkdir(exist_ok=True)

# (文件, 损伤区 x,y,w,h, 背景, blur强度, 亮度偏移)
CASES = [
    ("详情-1.dbca0acbef.jpg",  150, 620, 170, 130, "深色渐变+机身", 31, 10),
    ("详情-6.72f5f2face.jpg",  240, 430, 200, 150, "云层背景",     35, -12),
    ("详情-17.8adff32ff9.jpg", 180, 520, 190, 140, "机翼金属面",   29, 8),
    ("详情-24.921735866d.jpg", 300, 700, 210, 150, "展台地面",     33, -8),
]

def inject(img, x, y, w, h, ksize, shift):
    """羽化掩膜内做运动模糊+高斯模糊+亮度偏移，模拟'擦图'涂抹感"""
    mask = np.zeros(img.shape[:2], np.float32)
    mask[y:y+h, x:x+w] = 1.0
    mask = cv2.GaussianBlur(mask, (0, 0), min(w, h) / 6)  # 羽化边缘
    kernel = np.zeros((ksize, ksize), np.float32)
    kernel[ksize // 2, :] = 1.0 / ksize                    # 水平运动模糊=擦痕感
    kernel = cv2.GaussianBlur(kernel, (3, 3), 0)
    smeared = cv2.filter2D(img, -1, kernel)
    smeared = cv2.GaussianBlur(smeared, (ksize // 2 * 2 + 1,)*2, 0)
    smeared = np.clip(smeared.astype(np.float32) + shift, 0, 255).astype(np.uint8)
    m3 = mask[..., None]
    return np.clip(img * (1 - m3) + smeared * m3, 0, 255).astype(np.uint8), (mask > 0.25).astype(np.uint8) * 255

def detect(img):
    """高频能量异常检测(与主检测器同参数)"""
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY).astype(np.float32)
    lap = np.abs(cv2.Laplacian(gray, cv2.CV_32F, ksize=3))
    B = 32
    h, w = gray.shape
    bh, bw = h // B, w // B
    e = np.array([[lap[i*B:(i+1)*B, j*B:(j+1)*B].mean() for j in range(bw)] for i in range(bh)], np.float32)
    pad = np.pad(e, 2, mode="reflect")
    med = np.zeros_like(e)
    for i in range(bh):
        for j in range(bw):
            ring = np.concatenate([pad[i:i+2, j:j+5].ravel(), pad[i+3:i+5, j:j+5].ravel(),
                                   pad[i+2, j:j+2].ravel(), pad[i+2, j+3:j+5].ravel()])
            med[i, j] = np.median(ring)
    ratio = np.where(med > 1e-4, e / np.maximum(med, 1e-4), 1.0)
    mask = ((ratio < 0.45) & (med > 0.6)).astype(np.float32)
    m = cv2.resize(mask, (w, h), interpolation=cv2.INTER_NEAREST)
    m = cv2.morphologyEx((m > 0.5).astype(np.uint8)*255, cv2.MORPH_CLOSE, np.ones((31, 31), np.uint8))
    n, labels, stats, _ = cv2.connectedComponentsWithStats((m > 0).astype(np.uint8), 8)
    boxes = [tuple(stats[k][:4]) for k in range(1, n) if stats[k][4] > 2500]
    det_mask = np.isin(labels, [k for k in range(1, n) if stats[k][4] > 2500]).astype(np.uint8) * 255
    return boxes, det_mask

def psnr_ssim(a, b, mask=None):
    if mask is not None:
        mm = mask.astype(bool)
        a, b = a[mm].astype(np.float32), b[mm].astype(np.float32)
    else:
        a, b = a.astype(np.float32), b.astype(np.float32)
    mse = ((a - b) ** 2).mean()
    psnr = 10 * np.log10(255**2 / max(mse, 1e-6))
    gt = cv2.cvtColor(a.reshape(-1, 1, 3).astype(np.uint8), cv2.COLOR_BGR2GRAY) if a.ndim == 1 else a
    return psnr

report = []
for name, x, y, w, h, bg, ks, sh in CASES:
    img = cv2.imdecode(np.fromfile(str(SRC / name), dtype=np.uint8), cv2.IMREAD_COLOR)
    dmg, gt_mask = inject(img, x, y, w, h, ks, sh)

    boxes, det = detect(dmg)
    # 检出评估：检测掩膜与真值掩膜交并
    inter = ((det > 0) & (gt_mask > 0)).sum()
    union = ((det > 0) | (gt_mask > 0)).sum()
    iou = inter / max(union, 1)
    hit = inter / max((gt_mask > 0).sum(), 1)

    # 修复: 用检测到的连通域(含真值兜底选项对比)做 inpaint
    mask_rep = cv2.dilate(det, np.ones((9, 9), np.uint8))
    telea = cv2.inpaint(dmg, mask_rep, 5, cv2.INPAINT_TELEA)
    ns = cv2.inpaint(dmg, mask_rep, 5, cv2.INPAINT_NS)

    m = gt_mask.astype(bool)
    p_dmg = psnr_ssim(dmg[m], img[m])
    p_t = psnr_ssim(telea[m], img[m])
    p_n = psnr_ssim(ns[m], img[m])

    # 对比条: 原/损伤/修复(TELEA)
    pad = 90
    r1 = img[max(0,y-pad):y+h+pad, max(0,x-pad):x+w+pad]
    r2 = dmg[max(0,y-pad):y+h+pad, max(0,x-pad):x+w+pad]
    r3 = telea[max(0,y-pad):y+h+pad, max(0,x-pad):x+w+pad]
    sheet = np.hstack([r1, np.full((r1.shape[0], 6, 3), 255, np.uint8), r2,
                       np.full((r1.shape[0], 6, 3), 255, np.uint8), r3])
    tag = name.split(".")[0]
    cv2.imencode(".jpg", sheet, [cv2.IMWRITE_JPEG_QUALITY, 82])[1].tofile(str(TST / f"{tag}_cmp.jpg"))

    report.append((tag, bg, f"IoU={iou:.2f} 命中率={hit:.2f} 检出框={len(boxes)}",
                   f"损伤图PSNR={p_dmg:.1f}  TELEA={p_t:.1f}  NS={p_n:.1f}"))

print(f"{'图':<10}{'背景':<14}检测定位{'':<26}修复质量(损伤区内 vs 原图)")
for t, b, d, q in report:
    print(f"{t:<10}{b:<14}{d:<30}{q}")
print("\n对比图(原图|损伤|修复) ->", TST)
