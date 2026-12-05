# -*- coding: utf-8 -*-
"""P1-3/P1-1 定向回归：对比 P0-4 基线的告警、真实溢出、damage、行数。"""
import json
import subprocess
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_p13p11"
OUT.mkdir(exist_ok=True)
BASE = SRC / "_p04"

CASES = ["详情-1.dbca0acbef.jpg", "详情-3.f9ef66fbbd.jpg", "详情-10.6567abbd85.jpg",
         "详情-11.b6bef82ee3.jpg", "详情-12.0e2173a94d.jpg", "详情-22.f5225cb48b.jpg",
         "详情-24.921735866d.jpg", "详情-26.5fe9b718b4.jpg"]

def codes(d):
    out = {}
    for w in d.get("warnings") or []:
        code = w.split("@")[0].split(":")[0]
        out[code] = out.get(code, 0) + 1
    return out

print(f"{'图':26s}{'基线告警':>10s}{'新告警':>10s}{'too-long':>12s}{'overflow':>10s}{'damage':>9s}")
for name in CASES:
    tag = name.split(".")[0].replace("详情-", "p")
    subprocess.run(["curl.exe", "-s", "-m", "300", "-o", str(OUT / f"{tag}.json"),
                    "-X", "POST", "http://localhost:8083/api/translate",
                    "-F", f"image=@{name};type=image/jpeg",
                    "-F", "sourceLang=auto", "-F", "targetLang=en"], cwd=str(SRC))
    try:
        now = json.loads((OUT / f"{tag}.json").read_text(encoding="utf-8"))
        old = json.loads((BASE / f"{tag}.json").read_text(encoding="utf-8"))
        ow, nw = codes(old), codes(now)
        print(f"{name:26s}{sum(ow.values()):10d}{sum(nw.values()):10d}"
              f"{nw.get('uN:too-long', 0):12d}{nw.get('render:overflow', 0):10d}"
              f"{now['damage']['score']:9.2f}")
    except Exception as e:
        print(f"{name:26s} ERROR {e}")
