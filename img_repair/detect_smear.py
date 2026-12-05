# -*- coding: utf-8 -*-
"""检测电商详情图中可能的'擦图/抹除'痕迹：
分块高频能量 + 局部对比异常 -> 标注可疑区域并导出裁剪图。"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_analysis"
OUT.mkdir(exist_ok=True)

BLOCK = 32
files = sorted(SRC.glob("详情-*.jpg"))

for f in files:
    img = cv2.imdecode(np.fromfile(str(f), dtype=np.uint8), cv2.IMREAD_COLOR)
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY).astype(np.float32)
    h, w = gray.shape

    # 高频能量（拉普拉斯绝对值）按块统计
    lap = np.abs(cv2.Laplacian(gray, cv2.CV_32F, ksize=3))
    bh, bw = h // BLOCK, w // BLOCK
    energy = np.zeros((bh, bw), np.float32)
    for i in range(bh):
        for j in range(bw):
            energy[i, j] = lap[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].mean()

    # 与环形邻域中位数比较，能量显著偏低的块为嫌疑（过度平滑/被抹除）
    med = np.zeros_like(energy)
    pad = np.pad(energy, 2, mode="reflect")
    for i in range(bh):
        for j in range(bw):
            ring = np.concatenate([pad[i:i+2, j:j+5].ravel(),
                                   pad[i+3:i+5, j:j+5].ravel(),
                                   pad[i+2, j:j+2].ravel(), pad[i+2, j+3:j+5].ravel()])
            med[i, j] = np.median(ring)

    ratio = np.where(med > 1e-4, energy / np.maximum(med, 1e-4), 1.0)
    # 只关心原本应有纹理的地方（邻域中位数本身够高），排除纯色渐变背景
    mask = (ratio < 0.30) & (med > 0.6)
    maskf = mask.astype(np.float32)
    masku8 = cv2.resize(maskf, (w, h), interpolation=cv2.INTER_NEAREST)

    # 形态学清理 + 连通域
    m = cv2.morphologyEx(masku8, cv2.MORPH_OPEN, np.ones((9, 9), np.uint8))
    m = cv2.morphologyEx(m, cv2.MORPH_CLOSE, np.ones((25, 25), np.uint8))
    m = (m > 0.5).astype(np.uint8) * 255
    n, labels, stats, _ = cv2.connectedComponentsWithStats(m, 8)

    annot = img.copy()
    boxes = []
    for k in range(1, n):
        x, y, bw2, bh2, area = stats[k]
        if area < 2500:      # 忽略微小区块
            continue
        boxes.append((x, y, bw2, bh2, area))
        cv2.rectangle(annot, (x, y), (x+bw2, y+bh2), (0, 0, 255), 3)
        cv2.putText(annot, f"#{k}", (x+4, y+22), cv2.FONT_HERSHEY_SIMPLEX, 0.7, (0, 0, 255), 2)

    # 低频可视化热图
    heat = cv2.normalize(energy, None, 0, 255, cv2.NORM_MINMAX).astype(np.uint8)
    heat = cv2.applyColorMap(cv2.resize(heat, (w, h), interpolation=cv2.INTER_NEAREST), cv2.COLORMAP_JET)

    cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 60])[1].tofile(str(OUT / f"{f.stem}_orig.jpg"))
    cv2.imencode(".jpg", annot, [cv2.IMWRITE_JPEG_QUALITY, 70])[1].tofile(str(OUT / f"{f.stem}_annot.jpg"))
    cv2.imencode(".jpg", heat, [cv2.IMWRITE_JPEG_QUALITY, 50])[1].tofile(str(OUT / f"{f.stem}_heat.jpg"))

    if boxes:
        print(f"{f.name}: {len(boxes)} candidates")
        for x, y, bw2, bh2, area in boxes:
            print(f"   box x={x} y={y} w={bw2} h={bh2} area={area}")
            cx1, cy1 = max(0, x-60), max(0, y-60)
            cx2, cy2 = min(w, x+bw2+60), min(h, y+bh2+60)
            crop = img[cy1:cy2, cx1:cx2]
            crop = cv2.resize(crop, None, fx=min(2, 900/max(crop.shape[1],1)), fy=min(2, 900/max(crop.shape[1],1)))
            cv2.imencode(".jpg", crop, [cv2.IMWRITE_JPEG_QUALITY, 80])[1].tofile(
                str(OUT / f"{f.stem}_crop_{x}_{y}.jpg"))
    else:
        print(f"{f.name}: clean")
print("done ->", OUT)
