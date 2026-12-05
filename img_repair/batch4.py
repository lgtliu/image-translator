# -*- coding: utf-8 -*-
"""批量翻译 26 张详情图(en 目标)，下载结果，汇总损伤报告"""
import json
import subprocess
import time
from pathlib import Path

SRC = Path(r"E:\ligua\Documents\demo1\img_repair")
import os
OUT = SRC / ("_batch4" if os.environ.get("BATCH2") else "_batch")
OUT.mkdir(exist_ok=True)

files = sorted(SRC.glob("详情-*.jpg"))
summary = []
for f in files:
    tag = f.name.split(".")[0].replace("详情-", "p")
    t0 = time.time()
    r = subprocess.run(["curl.exe", "-s", "-m", "600", "-o", str(OUT / f"{tag}.json"),
                        "-X", "POST", "http://localhost:8080/api/translate",
                        "-F", f"image=@{f.name};type=image/jpeg",
                        "-F", "sourceLang=auto", "-F", "targetLang=en"],
                       cwd=str(SRC))
    dt = time.time() - t0
    try:
        d = json.loads((OUT / f"{tag}.json").read_text(encoding="utf-8"))
    except Exception:
        summary.append((f.name, "HTTP/解析失败", dt))
        continue
    if "error" in d:
        summary.append((f.name, "ERROR: " + d["error"], dt))
        continue
    dmg = d["damage"]
    n_lines = len(d["lines"])
    n_warn = len(d["warnings"])
    # 下载结果图
    subprocess.run(["curl.exe", "-s", "-o", str(OUT / f"{tag}_result.png"),
                    "http://localhost:8080" + d["image"]])
    issues = dmg.get("issues", [])
    worst = max((i["severity"] for i in issues), default=0.0)
    kinds = {}
    for i in issues:
        kinds[i["label"]] = kinds.get(i["label"], 0) + 1
    summary.append((f.name,
                    f"{'DAMAGED' if dmg['damaged'] else 'ok':8s} lines={n_lines:2d} warn={n_warn} "
                    f"score={dmg['score']:.2f} {kinds}", dt))
    print(f"{f.name} {summary[-1][1]} ({dt:.0f}s)", flush=True)

Path(OUT / "summary.txt").write_text(
    "\n".join(f"{a} | {b} | {c:.0f}s" for a, b, c in summary), encoding="utf-8")
bad = [s for s in summary if "DAMAGED" in s[1] or "ERROR" in s[1]]
print("\n==== 损伤用例 ====")
for a, b, c in bad:
    print(a, b)
