# -*- coding: utf-8 -*-
"""JPEG 块效应(banding/blockiness)一致性检测：
正常整体压缩的图块效应均匀；擦除/涂抹/贴片后重存区域的块效应水平会异常。"""
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_analysis"

def blockiness(gray):
    """相邻像素列/行差分在 8 的倍数边界 vs 非边界的比值图（局部）"""
    dx = np.abs(np.diff(gray.astype(np.float32), axis=1))
    dy = np.abs(np.diff(gray.astype(np.float32), axis=0))
    h, w = gray.shape
    bmap = np.zeros((h // 16, w // 16), np.float32)
    for i in range(h // 16):
        for j in range(w // 16):
            blk = dx[i*16:(i+1)*16, j*16:(j+1)*16]
            blk_y = dy[i*16:(i+1)*16, j*16:(j+1)*16]
            col8 = blk[:, 7::8].mean() if blk[:, 7::8].size else 0
            row8 = blk_y[7::8, :].mean() if blk_y[7::8, :].size else 0
            other = (blk.mean() + blk_y.mean()) / 2 + 1e-6
            bmap[i, j] = (col8 + row8) / 2 / other
    return bmap

for f in sorted(SRC.glob("详情-*.jpg")):
    img = cv2.imdecode(np.fromfile(str(f), dtype=np.uint8), cv2.IMREAD_COLOR)
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    b = blockiness(gray)
    med = np.median(b)
    # 块效应显著偏离中位数（过高=贴片重压，过低=涂抹平滑）的区块
    mask = (np.abs(b - med) > 1.2) & ((b > 2.2) | (b < 0.45))
    cnt = int(mask.sum())
    print(f"{f.name}: median={med:.3f}  anomalous_blocks={cnt}/{b.size}")
    if cnt:
        mm = cv2.resize(mask.astype(np.uint8) * 255, (img.shape[1], img.shape[0]),
                        interpolation=cv2.INTER_NEAREST)
        mm = cv2.dilate(mm, np.ones((15, 15), np.uint8))
        ys, xs = np.where(mm > 0)
        if len(xs):
            x1, x2, y1, y2 = xs.min(), xs.max(), ys.min(), ys.max()
            print(f"   region: x={x1}..{x2} y={y1}..{y2}")
            crop = img[max(0,y1-40):y2+40, max(0,x1-40):x2+40]
            cv2.imencode(".jpg", crop, [cv2.IMWRITE_JPEG_QUALITY, 82])[1].tofile(
                str(OUT / f"{f.stem}_bk_{x1}_{y1}.jpg"))
print("done")
