# -*- coding: utf-8 -*-
"""针对性修复工具：对确认的擦图区域做保边 inpaint。
用法: python repair_patch.py <图片路径> x y w h [radius]
- 仅处理指定矩形区域，其余像素逐字节保持不变（输出 PNG 避免二次 JPEG 损耗）
- 默认 TELEA 算法，适合平滑背景；强纹理区域建议 radius 取小值后目视复核
"""
import sys
import cv2
import numpy as np

p = sys.argv[1]
x, y, w, h = map(int, sys.argv[2:6])
r = int(sys.argv[6]) if len(sys.argv) > 6 else 4

img = cv2.imdecode(np.fromfile(p, dtype=np.uint8), cv2.IMREAD_COLOR)
mask = np.zeros(img.shape[:2], np.uint8)
mask[y:y+h, x:x+w] = 255
out = cv2.inpaint(img, mask, r, cv2.INPAINT_TELEA)
dst = p.rsplit(".", 1)[0] + "_repaired.png"
cv2.imencode(".png", out)[1].tofile(dst)
print("saved ->", dst)
