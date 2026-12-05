# -*- coding: utf-8 -*-
"""参数网格搜索：目标 = 详情-10/20 照片区大(覆盖盒子)、详情-24/12/26 占比小(不误标设计文字)"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")

def detect(img, BLOCK, satThr, edgeThr, diverseThr):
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
            if colorful.sum() < 10:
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
        if stats[k, cv2.CC_STAT_AREA] >= total * 0.04:
            keep[labels == k] = True
    keep = cv2.morphologyEx(keep.astype(np.uint8), cv2.MORPH_CLOSE,
                            np.ones((5, 5), np.uint8)).astype(bool)
    return keep

imgs = {}
for name in ["详情-10.6567abbd85.jpg", "详情-20.fd002cac4f.jpg", "详情-24.921735866d.jpg",
             "详情-12.0e2173a94d.jpg", "详情-26.5fe9b718b4.jpg", "详情-1.dbca0acbef.jpg"]:
    imgs[name.split('.')[0]] = cv2.imdecode(np.fromfile(str(SRC / name), dtype=np.uint8), 1)

grid = [(16, 0.20, 0.20, 2), (16, 0.15, 0.15, 2), (12, 0.20, 0.20, 2),
        (16, 0.25, 0.25, 2), (16, 0.15, 0.25, 3), (12, 0.15, 0.15, 2)]
for p in grid:
    out = []
    for tag, im in imgs.items():
        out.append(f"{tag}={detect(im, *p).mean()*100:.0f}%")
    print(p, " ".join(out), flush=True)
