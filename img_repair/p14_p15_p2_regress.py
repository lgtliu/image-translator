# -*- coding: utf-8 -*-
"""P1-4/P1-5/P2 定向回归：对比 P1-2 基线。"""
import json
import subprocess
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_p14p15p2"
OUT.mkdir(exist_ok=True)
BASE = SRC / "_p12"

CASES = ["详情-1.dbca0acbef.jpg", "详情-3.f9ef66fbbd.jpg", "详情-10.6567abbd85.jpg",
         "详情-11.b6bef82ee3.jpg", "详情-12.0e2173a94d.jpg", "详情-22.f5225cb48b.jpg",
         "详情-24.921735866d.jpg", "详情-26.5fe9b718b4.jpg"]

def codes(d):
    out = {}
    for w in d.get("warnings") or []:
        c = w.split("@")[0].split(":")[0]
        out[c] = out.get(c, 0) + 1
    return out

print(f"{'图':26s}{'行数':>8s}{'告警':>8s}{'damage':>9s}{'状态':>10s}{'stats':>12s}")
for name in CASES:
    tag = name.split(".")[0].replace("详情-", "p")
    subprocess.run(["curl.exe", "-s", "-m", "300", "-o", str(OUT / f"{tag}.json"),
                    "-X", "POST", "http://localhost:8083/api/translate",
                    "-F", f"image=@{name};type=image/jpeg",
                    "-F", "sourceLang=auto", "-F", "targetLang=en"], cwd=str(SRC))
    try:
        now = json.loads((OUT / f"{tag}.json").read_text(encoding="utf-8"))
        old = json.loads((BASE / f"{tag}.json").read_text(encoding="utf-8"))
        st = now.get("stats") or {}
        print(f"{name:26s}{len(now['lines'])-len(old['lines']):+8d}{sum(codes(now).values()):8d}"
              f"{now['damage']['score']:9.2f}{str(now.get('status')):>10s}"
              f"{st.get('noise', 0):12d}")
    except Exception as e:
        print(f"{name:26s} ERROR {e}")
