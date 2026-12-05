# -*- coding: utf-8 -*-
"""原型 v5：组件外接矩形填充 + 最终阈值验证"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")

def detect(img, BLOCK=48, satThr=0.10, edgeThr=0.02, diverseThr=2, minFrac=0.04, fillDensity=0.40):
    h, w = img.shape[:2]
    small = cv2.resize(img, (360, int(h * 360 / w)))
    hsv = cv2.cvtColor(small, cv2.COLOR_BGR2HSV)
    H, W = small.shape[:2]
    hue, sat, val = hsv[:, :, 0].astype(int), hsv[:, :, 1].astype(int), hsv[:, :, 2].astype(int)
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY).astype(np.float32)
    gx = cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3)
    gy = cv2.Sobel(gray, cv2.CV_32F, 0, 1, ksize=3)
    grad = np.sqrt(gx * gx + gy * gy)
    bh, bw = max(1, H // BLOCK), max(1, W // BLOCK)
    photo = np.zeros((bh, bw), bool)
    for i in range(bh):
        for j in range(bw):
            hs = hue[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            ss = sat[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            vv = val[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            g = grad[i*BLOCK:(i+1)*BLOCK, j*BLOCK:(j+1)*BLOCK].ravel()
            colorful = (ss > 70) & (vv > 60)
            if colorful.sum() < BLOCK:
                continue
            bins = np.zeros(6, int)
            for hb in hs[colorful]:
                bins[int(hb // 30)] += 1
            diverse = sum(1 for b in bins if b >= 0.08 * colorful.sum())
            photo[i, j] = (colorful.mean() > satThr and diverse >= diverseThr
                           and (g > 60).mean() > edgeThr)
    n, labels, stats, _ = cv2.connectedComponentsWithStats(photo.astype(np.uint8), 8)
    total = bh * bw
    keep = np.zeros((bh, bw), bool)
    for k in range(1, n):
        if stats[k, cv2.CC_STAT_AREA] >= total * minFrac:
            x, y, ww, hh = stats[k, 0], stats[k, 1], stats[k, 2], stats[k, 3]
            rect = photo[y:y+hh, x:x+ww]
            if rect.mean() >= fillDensity:      # 组件在其外接矩形内足够致密 → 视为整块照片
                keep[y:y+hh, x:x+ww] = True
            else:
                keep[labels == k] = True
    keep = cv2.morphologyEx(keep.astype(np.uint8), cv2.MORPH_CLOSE,
                            np.ones((3, 3), np.uint8)).astype(bool)
    return keep

for name in ["详情-10.6567abbd85.jpg", "详情-20.fd002cac4f.jpg", "详情-21.6821e32729.jpg",
             "详情-24.921735866d.jpg", "详情-12.0e2173a94d.jpg", "详情-26.5fe9b718b4.jpg",
             "详情-1.dbca0acbef.jpg", "详情-2.de7a16c117.jpg", "详情-25.f8f2787cb2.jpg",
             "详情-11.b6bef82ee3.jpg"]:
    img = cv2.imdecode(np.fromfile(str(SRC / name), dtype=np.uint8), 1)
    keep = detect(img)
    print(f"{name}: {keep.mean()*100:.0f}%", flush=True)
    h, w = img.shape[:2]
    small = cv2.resize(img, (360, int(h * 360 / w)))
    H, W = small.shape[:2]
    mask_full = cv2.resize(keep.astype(np.uint8) * 255, (W, H), interpolation=cv2.INTER_NEAREST)
    overlay = small.copy()
    m = mask_full > 0
    overlay[m] = (0.4 * overlay[m] + 0.6 * np.array([0, 0, 255])).astype(np.uint8)
    cv2.imencode(".jpg", np.hstack([small, overlay]), [cv2.IMWRITE_JPEG_QUALITY, 75])[1].tofile(
        str(SRC / "_analysis" / f"photo5_{name.split('.')[0]}.jpg"))
print("saved")
