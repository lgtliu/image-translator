# -*- coding: utf-8 -*-
"""汇总 _batch 下全部翻译损伤报告"""
import json
from pathlib import Path

OUT = Path(r"E:\ligua\Documents\demo1\img_repair\_batch")
rows = []
for j in sorted(OUT.glob("p*.json")):
    d = json.loads(j.read_text(encoding="utf-8"))
    if "error" in d:
        rows.append((j.stem, "ERROR: " + str(d["error"])[:60], 0))
        continue
    dm = d["damage"]
    kinds = {}
    for i in dm.get("issues", []):
        kinds[i["label"]] = kinds.get(i["label"], 0) + 1
    rows.append((j.stem,
                 ("DAMAGED" if dm["damaged"] else "ok"),
                 f"score={dm['score']:.2f} lines={len(d['lines']):2d} warn={len(d['warnings']):2d} {kinds}"))

ok = sum(1 for r in rows if r[1] == "ok")
print(f"总计 {len(rows)} 张: ok={ok}, damaged={len(rows)-ok}")
for a, b, c in rows:
    print(f"{a:5s} {b:8s} {c}")
