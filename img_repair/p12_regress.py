# -*- coding: utf-8 -*-
"""P1-2 定向回归：对比 P1-3/P1-1 基线的 rotation、告警、damage、行数。"""
import json
import subprocess
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_p12"
OUT.mkdir(exist_ok=True)
BASE = SRC / "_p13p11"

CASES = ["详情-1.dbca0acbef.jpg", "详情-3.f9ef66fbbd.jpg", "详情-10.6567abbd85.jpg",
         "详情-11.b6bef82ee3.jpg", "详情-12.0e2173a94d.jpg", "详情-22.f5225cb48b.jpg",
         "详情-24.921735866d.jpg", "详情-26.5fe9b718b4.jpg"]

def codes(d):
    out = {}
    for w in d.get("warnings") or []:
        c = w.split("@")[0].split(":")[0]
        out[c] = out.get(c, 0) + 1
    return out

def rotations(d):
    return [b.get("rotation", 0) for b in ((d.get("edit") or {}).get("blocks") or [])
            if abs(b.get("rotation", 0)) > 0.05]

print(f"{'图':26s}{'基线告警':>9s}{'新告警':>9s}{'旋转块':>9s}{'compact':>9s}{'damage':>9s}")
for name in CASES:
    tag = name.split(".")[0].replace("详情-", "p")
    subprocess.run(["curl.exe", "-s", "-m", "300", "-o", str(OUT / f"{tag}.json"),
                    "-X", "POST", "http://localhost:8083/api/translate",
                    "-F", f"image=@{name};type=image/jpeg",
                    "-F", "sourceLang=auto", "-F", "targetLang=en"], cwd=str(SRC))
    try:
        now = json.loads((OUT / f"{tag}.json").read_text(encoding="utf-8"))
        old = json.loads((BASE / f"{tag}.json").read_text(encoding="utf-8"))
        nw, ow = codes(now), codes(old)
        print(f"{name:26s}{sum(ow.values()):9d}{sum(nw.values()):9d}"
              f"{len(rotations(now)):9d}{nw.get('layout:compact', 0):9d}"
              f"{now['damage']['score']:9.2f}")
    except Exception as e:
        print(f"{name:26s} ERROR {e}")
