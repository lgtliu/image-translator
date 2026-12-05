# -*- coding: utf-8 -*-
"""照片区域检测阈值原型：验证 ① 盒装照片被标为照片区 ② 页面设计文字不被误标"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
TESTS = ["详情-10.6567abbd85.jpg", "详情-1.dbca0acbef.jpg", "详情-2.de7a16c117.jpg",
         "详情-12.0e2173a94d.jpg", "详情-17.8adff32ff9.jpg", "详情-20.fd002cac4f.jpg",
         "详情-26.5fe9b718b4.jpg", "详情-24.921735866d.jpg"]

BLOCK = 8
for name in TESTS:
    img = cv2.imdecode(np.fromfile(str(SRC / name), dtype=np.uint8), 1)
    h, w = img.shape[:2]
    sc = 360 / w
    small = cv2.resize(img, (360, int(h * sc)))
    hsv = cv2.cvtColor(small, cv2.COLOR_BGR2HSV)
    H, W = small.shape[:2]
    sat, val = hsv[:, :, 1].astype(int), hsv[:, :, 2].astype(int)
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY).astype(np.float32)
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)
    grad = np.sqrt(gx * gx + gy * gy)

    bh, bw = H // BLOCK, W // BLOCK
    photo = np.zeros((bh, bw), bool)
    for i in range(bh):
        for j in range(bw):
            s = sat[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK]
            v = val[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK]
            g = grad[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK]
            satFrac = ((s > 90) & (v > 60)).mean()
            edgeFrac = (g > 60).mean()
            photo[i, j] = satFrac > 0.30 or edgeFrac > 0.45

    # 连通域 + 面积过滤
    n, labels, stats, _ = cv2.connectedComponentsWithStats(photo.astype(np.uint8), 8)
    total = bh * bw
    keep = np.zeros((bh, bw), bool)
    for k in range(1, n):
        area = stats[k, cv2.CC_STAT_AREA]
        if area >= total * 0.05:
            keep[labels == k] = True
    # 闭运算补小洞
    keep = cv2.morphologyEx(keep.astype(np.uint8), cv2.MORPH_CLOSE,
                            np.ones((5, 5), np.uint8)).astype(bool)
    frac = keep.mean()
    print(f"{name}: 照片区占比 {frac*100:.0f}%", flush=True)

    # 可视化: 原图+掩膜叠加
    mask_full = cv2.resize(keep.astype(np.uint8) * 255, (W, H), interpolation=cv2.INTER_NEAREST)
    overlay = small.copy()
    overlay[mask_full > 0] = (0.4 * overlay[mask_full > 0] + 0.6 * np.array([0, 0, 255])).astype(np.uint8)
    cv2.imencode(".jpg", np.hstack([small, overlay]), [cv2.IMWRITE_JPEG_QUALITY, 75])[1].tofile(
        str(SRC / "_analysis" / f"photo_{name.split('.')[0]}.jpg"))
print("done")
