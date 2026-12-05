# -*- coding: utf-8 -*-
"""W1 定向回归：与 _batch6 基线对比 damage 分数"""
import json
import subprocess
import time
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_w1"
OUT.mkdir(exist_ok=True)
BASE = SRC / "_batch6"

CASES = ["详情-1.dbca0acbef.jpg", "详情-3.f9ef66fbbd.jpg", "详情-10.6567abbd85.jpg",
         "详情-11.b6bef82ee3.jpg", "详情-12.0e2173a94d.jpg", "详情-22.f5225cb48b.jpg",
         "详情-24.921735866d.jpg", "详情-26.5fe9b718b4.jpg"]

def sc(p):
    try:
        return json.loads(p.read_text(encoding="utf-8"))["damage"]["score"]
    except Exception:
        return None

print(f"{'图':26s}{'基线':>8s}{'W1':>8s}  变化  类型(W1)")
for name in CASES:
    tag = name.split(".")[0].replace("详情-", "p")
    t0 = time.time()
    subprocess.run(["curl.exe", "-s", "-m", "300", "-o", str(OUT / f"{tag}.json"),
                    "-X", "POST", "http://localhost:8083/api/translate",
                    "-F", f"image=@{name};type=image/jpeg",
                    "-F", "sourceLang=auto", "-F", "targetLang=en"], cwd=str(SRC))
    try:
        d = json.loads((OUT / f"{tag}.json").read_text(encoding="utf-8"))
        s2 = d["damage"]["score"]
        k = {}
        for i in d["damage"].get("issues", []):
            k[i["label"]] = k.get(i["label"], 0) + 1
    except Exception:
        print(f"{name:26s}  请求失败")
        continue
    s1 = sc(BASE / f"{tag}.json")
    delta = s2 - (s1 if s1 is not None else s2)
    mark = "改善" if delta < -0.03 else ("变差" if delta > 0.03 else "持平")
    b1 = d.get("lines") or []
    print(f"{name:26s}{(s1 if s1 is not None else 0):8.2f}{s2:8.2f}  {mark}  {k} "
          f"lines={len(b1)} {time.time()-t0:.0f}s")
