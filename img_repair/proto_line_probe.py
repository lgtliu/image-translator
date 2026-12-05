# -*- coding: utf-8 -*-
"""对比 行框内 彩色像素统计：设计文字框 vs 照片印刷字框"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")

CASES = [
    # (文件, x, y, w, h, 期望)
    ("详情-3.f9ef66fbbd.jpg", 135, 946, 162, 27, "设计说明(应保留)"),
    ("详情-3.f9ef66fbbd.jpg", 494, 947, 163, 24, "设计说明(应保留)"),
    ("详情-10.6567abbd85.jpg", 228, 336, 174, 78, "盒面轰20(应跳过)"),
    ("详情-10.6567abbd85.jpg", 393, 325, 104, 39, "盒面强国雄风(应跳过)"),
    ("详情-10.6567abbd85.jpg", 170, 400, 42, 40, "盒面森(应跳过)"),
    ("详情-12.0e2173a94d.jpg", 348, 495, 93, 31, "尺寸标注(应保留)"),
    ("详情-1.dbca0acbef.jpg", 68, 262, 101, 66, "封面标题(应保留)"),
    ("详情-24.921735866d.jpg", 300, 946, 300, 40, "注意事项(应保留)"),
]

print(f"{'case':22s} {'sat>90&v>60':>12s} {'sat>70&v>60':>12s} {'sat>120&v>90':>13s} {'hue桶>=2':>8s}")
for name, x, y, w, h, expect in CASES:
    img = cv2.imdecode(np.fromfile(str(SRC / name), dtype=np.uint8), 1)
    roi = img[y:y+h, x:x+w]
    hsv = cv2.cvtColor(roi, cv2.COLOR_BGR2HSV)
    s, v = hsv[:, :, 1].astype(int), hsv[:, :, 2].astype(int)
    hue = hsv[:, :, 0].astype(int)
    c1 = ((s > 90) & (v > 60)).mean()
    c2 = ((s > 70) & (v > 60)).mean()
    c3 = ((s > 120) & (v > 90)).mean()
    colorful = (s > 90) & (v > 60)
    bins = np.zeros(6, int)
    for hb in hue[colorful]:
        bins[int(hb // 30)] += 1
    diverse = sum(1 for b in bins if b >= 0.08 * max(1, colorful.sum()))
    print(f"{expect:22s} {c1:12.2f} {c2:12.2f} {c3:13.2f} {diverse:8d}")
