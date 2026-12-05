# -*- coding: utf-8 -*-
"""修复后回归：重测损伤最重用例，与 _batch 基线对比 damage 分数"""
import json
import subprocess
import time
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_retest"
OUT.mkdir(exist_ok=True)
BASE = SRC / "_batch"

CASES = ["详情-10.6567abbd85.jpg", "详情-20.fd002cac4f.jpg", "详情-21.6821e32729.jpg",
         "详情-3.f9ef66fbbd.jpg"]

def load(p):
    return json.loads(Path(p).read_text(encoding="utf-8"))

def score(d):
    dm = d["damage"]
    kinds = {}
    for i in dm.get("issues", []):
        kinds[i["label"]] = kinds.get(i["label"], 0) + 1
    return dm["score"], kinds, len(d["lines"]), len(d["warnings"])

print(f"{'图':26s} {'基线score':>9s} {'修复score':>9s}  变化  修复后类型")
for f in CASES:
    tag = f.split(".")[0].replace("详情-", "p")
    subprocess.run(["curl.exe", "-s", "-m", "600", "-o", str(OUT / f"{tag}.json"),
                    "-X", "POST", "http://localhost:8080/api/translate",
                    "-F", f"image=@{f.name if hasattr(f,'name') else f};type=image/jpeg",
                    "-F", "sourceLang=auto", "-F", "targetLang=en"], cwd=str(SRC))
    try:
        d2 = load(OUT / f"{tag}.json")
    except Exception:
        print(f"{f} 请求失败"); continue
    if "error" in d2:
        print(f"{f} ERROR {d2['error'][:50]}"); continue
    s2, k2, l2, w2 = score(d2)
    s1, k1, l1, w1 = score(load(BASE / f"{tag}.json"))
    subprocess.run(["curl.exe", "-s", "-o", str(OUT / f"{tag}_result.png"),
                    "http://localhost:8080" + d2["image"]])
    delta = s2 - s1
    arrow = "改善" if delta < -0.05 else ("变差" if delta > 0.05 else "持平")
    print(f"{f:26s} {s1:9.2f} {s2:9.2f}  {arrow}  {k2}")
