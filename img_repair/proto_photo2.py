# -*- coding: utf-8 -*-
"""照片区域检测原型 v2：hue 多样性 + 边缘密度"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
TESTS = ["详情-10.6567abbd85.jpg", "详情-1.dbca0acbef.jpg", "详情-2.de7a16c117.jpg",
         "详情-12.0e2173a94d.jpg", "详情-17.8adff32ff9.jpg", "详情-20.fd002cac4f.jpg",
         "详情-26.5fe9b718b4.jpg", "详情-24.921735866d.jpg", "详情-9.20ebebe176.jpg"]

BLOCK = 8
for name in TESTS:
    img = cv2.imdecode(np.fromfile(str(SRC / name), dtype=np.uint8), 1)
    h, w = img.shape[:2]
    small = cv2.resize(img, (360, int(h * 360 / w)))
    hsv = cv2.cvtColor(small, cv2.COLOR_BGR2HSV)
    H, W = small.shape[:2]
    hue, sat, val = hsv[:, :, 0].astype(int), hsv[:, :, 1].astype(int), hsv[:, :, 2].astype(int)
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY).astype(np.float32)
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)
    grad = np.sqrt(gx * gx + gy * gy)

    bh, bw = H // BLOCK, W // BLOCK
    photo = np.zeros((bh, bw), bool)
    for i in range(bh):
        for j in range(bw):
            hs = hue[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            ss = sat[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            vv = val[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            g = grad[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            colorful = (ss > 70) & (vv > 60)
            satFrac = colorful.mean()
            edgeFrac = (g > 60).mean()
            # hue 多样性：显著 hue 桶（30° 一桶，占比>=8%）的数量
            hues = hs[colorful]
            bins = np.zeros(6, int)
            for hb in hues:
                bins[int(hb // 30)] += 1
            diverse = sum(1 for b in bins if b >= 0.08 * max(1, colorful.sum()))
            photo[i, j] = satFrac > 0.25 and diverse >= 2 and edgeFrac > 0.30

    n, labels, stats, _ = cv2.connectedComponentsWithStats(photo.astype(np.uint8), 8)
    total = bh * bw
    keep = np.zeros((bh, bw), bool)
    for k in range(1, n):
        if stats[k, cv2.CC_STAT_AREA] >= total * 0.05:
            keep[labels == k] = True
    keep = cv2.morphologyEx(keep.astype(np.uint8), cv2.MORPH_CLOSE,
                            np.ones((5, 5), np.uint8)).astype(bool)
    print(f"{name}: 照片区占比 {keep.mean()*100:.0f}%", flush=True)
    mask_full = cv2.resize(keep.astype(np.uint8) * 255, (W, H), interpolation=cv2.INTER_NEAREST)
    overlay = small.copy()
    m = mask_full > 0
    overlay[m] = (0.4 * overlay[m] + 0.6 * np.array([0, 0, 255])).astype(np.uint8)
    cv2.imencode(".jpg", np.hstack([small, overlay]), [cv2.IMWRITE_JPEG_QUALITY, 75])[1].tofile(
        str(SRC / "_analysis" / f"photo2_{name.split('.')[0]}.jpg"))
print("done")
