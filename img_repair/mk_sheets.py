# -*- coding: utf-8 -*-
"""生成 损伤用例 原图/结果并排对比图 + 损伤框标注"""
import json
import cv2
import numpy as np
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_batch"

def rd(p):
    return cv2.imdecode(np.fromfile(str(p), dtype=np.uint8), 1)

pairs = [("详情-1.dbca0acbef.jpg", "p1"), ("详情-10.6567abbd85.jpg", "p10"),
         ("详情-26.5fe9b718b4.jpg", "p26"), ("详情-22.f5225cb48b.jpg", "p22")]
for src, tag in pairs:
    a = rd(SRC / src)
    b = cv2.imread(str(OUT / f"{tag}_result.png"))
    h = min(a.shape[0], b.shape[0]); w = min(a.shape[1], b.shape[1])
    d = json.loads((OUT / f"{tag}.json").read_text(encoding="utf-8"))
    annot = b[:h, :w].copy()
    for i in d["damage"].get("issues", []):
        x, y, ww, hh = i["x"], i["y"], i["width"], i["height"]
        color = (0, 0, 255) if i["type"] == "patch" else ((0, 128, 255) if i["type"] == "residual" else (255, 0, 255))
        cv2.rectangle(annot, (x, y), (x + ww, y + hh), color, 2)
        cv2.putText(annot, i["label"], (x, max(12, y - 4)), cv2.FONT_HERSHEY_SIMPLEX, 0.45, color, 1)
    # 原图 / 损伤标注 并排
    sc = 480 / h
    sheet = np.hstack([cv2.resize(a[:h, :w], (int(w * sc), 480)),
                       cv2.resize(annot, (int(w * sc), 480))])
    cv2.imencode(".jpg", sheet, [cv2.IMWRITE_JPEG_QUALITY, 82])[1].tofile(str(OUT / f"{tag}_damage.jpg"))
    print(tag, "saved", len(d["damage"].get("issues", [])), "issues")
