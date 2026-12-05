# -*- coding: utf-8 -*-
"""P0-4 定向回归：对比 W1 与当前响应的 CJK 残留、行数、damage。"""
import json
import re
import subprocess
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
OUT = SRC / "_p04"
OUT.mkdir(exist_ok=True)
BASE = SRC / "_w1"
CJK = re.compile(r"[\u4e00-\u9fff]")

CASES = ["详情-1.dbca0acbef.jpg", "详情-3.f9ef66fbbd.jpg", "详情-10.6567abbd85.jpg",
         "详情-11.b6bef82ee3.jpg", "详情-12.0e2173a94d.jpg", "详情-22.f5225cb48b.jpg",
         "详情-24.921735866d.jpg", "详情-26.5fe9b718b4.jpg"]

def cjk_hits(d):
    return [(l["original"], l["translated"]) for l in (d.get("lines") or [])
            if CJK.search(l.get("translated") or "")]

print(f"{'图':26s}{'W1 CJK':>9s}{'Now CJK':>9s}{'行数变化':>10s}{'damage':>10s}")
for name in CASES:
    tag = name.split(".")[0].replace("详情-", "p")
    subprocess.run(["curl.exe", "-s", "-m", "300", "-o", str(OUT / f"{tag}.json"),
                    "-X", "POST", "http://localhost:8083/api/translate",
                    "-F", f"image=@{name};type=image/jpeg",
                    "-F", "sourceLang=auto", "-F", "targetLang=en"], cwd=str(SRC))
    try:
        now = json.loads((OUT / f"{tag}.json").read_text(encoding="utf-8"))
        old = json.loads((BASE / f"{tag}.json").read_text(encoding="utf-8"))
        print(f"{name:26s}{len(cjk_hits(old)):9d}{len(cjk_hits(now)):9d}"
              f"{len(now['lines'])-len(old['lines']):10d}{now['damage']['score']:10.2f}")
        for pair in cjk_hits(now)[:3]:
            print("   CJK:", pair[0], "=>", pair[1])
    except Exception as e:
        print(f"{name:26s} ERROR {e}")
