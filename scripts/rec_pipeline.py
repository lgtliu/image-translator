#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""rec 数据集构建与新旧模型对比评估。

子命令：
  build  合并多批行裁图 -> dataset/{images,train.txt,val.txt,pending.txt,dropped.txt}
  eval   在同一验证集上跑旧 / 新 rec.onnx，输出整行命中率与字符错误率

依赖：paddlepaddle（训练/导出）、onnxruntime（评估）、opencv-python、numpy。
运行环境：项目根下的 .venv-ocr（见 docs/OCR模型微调-rec训练说明.md）。
"""
import argparse
import io
import os
import random
import sys
from collections import OrderedDict

ENCODING = "utf-8"


def _read_lines(path):
    if not os.path.exists(path):
        return []
    with io.open(path, "r", encoding=ENCODING) as f:
        return [l.rstrip("\n") for l in f if l.strip()]


def _write_lines(path, lines):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with io.open(path, "w", encoding=ENCODING, newline="\n") as f:
        for l in lines:
            f.write(l + "\n")


def cmd_build(args):
    import shutil

    batches = [os.path.abspath(b) for b in args.batches.split(";") if b.strip()]
    out = os.path.abspath(args.out)
    img_dir = os.path.join(out, "images")
    os.makedirs(img_dir, exist_ok=True)

    labels, low, dup = OrderedDict(), {}, 0
    for batch in batches:
        for p in ("train.txt", "low.txt"):
            src = os.path.join(batch, p)
            if not os.path.exists(src):
                continue
            for line in _read_lines(src):
                parts = line.split("\t")
                if len(parts) < 2:
                    continue
                img, text = parts[0], parts[1]
                if p == "low.txt":
                    low[img] = True
                    continue
                if img in labels:
                    dup += 1
                    continue
                labels[img] = text
        for name in os.listdir(os.path.join(batch, "images")) if os.path.isdir(os.path.join(batch, "images")) else []:
            src_img = os.path.join(batch, "images", name)
            dst_img = os.path.join(img_dir, name)
            if os.path.isfile(src_img):
                shutil.copyfile(src_img, dst_img)

    clean, pending, dropped = [], [], []
    for img, text in labels.items():
        if img in low:
            pending.append("%s\t%s" % (img, text))
            continue
        if len(text.strip()) < 2 or not any(c.isalnum() for c in text):
            dropped.append("%s\t%s" % (img, text))
            continue
        clean.append("%s\t%s" % (img, text))

    random.Random(args.seed).shuffle(clean)
    val_n = max(1, int(len(clean) * args.val_ratio))
    val, train = clean[:val_n], clean[val_n:]

    _write_lines(os.path.join(out, "train.txt"), train)
    _write_lines(os.path.join(out, "val.txt"), val)
    _write_lines(os.path.join(out, "pending.txt"), pending)
    _write_lines(os.path.join(out, "dropped.txt"), dropped)

    print("[build] images=%d label=%d dup_skipped=%d" % (len(os.listdir(img_dir)), len(labels), dup))
    print("[build] clean=%d -> train=%d val=%d | pending=%d dropped=%d"
          % (len(clean), len(train), len(val), len(pending), len(dropped)))
    if len(clean) < 300:
        print("[build] 警告：有效样本 < 300，微调容易过拟合，建议先扩数据")


def _load_dict(path):
    with io.open(path, encoding=ENCODING) as f:
        lines = [l.rstrip("\n") for l in f]
    return ["blank"] + [l.strip() for l in lines]


def _prep(path, height, w_min):
    import cv2
    import numpy as np

    img = cv2.imdecode(np.fromfile(path, dtype=np.uint8), cv2.IMREAD_COLOR)
    if img is None:
        raise RuntimeError("无法读取图片: " + path)
    h, w = img.shape[:2]
    ratio = max(float(w_min) / height, float(w) / h)
    tw = int(height * ratio)
    resized = cv2.resize(img, (tw, height), interpolation=cv2.INTER_LINEAR)
    x = (resized.astype(np.float32) / 255.0 - 0.5) / 0.5
    return x.transpose(2, 0, 1)[None, ...]


def _ctc_decode(logits, chars):
    import numpy as np

    idx = logits[0].argmax(axis=-1)
    out, prev = [], -1
    for t, i in enumerate(idx):
        if i != prev and i != 0 and i < len(chars):
            out.append(chars[i])
        prev = i
    return "".join(out)


def _edit_distance(a, b):
    dp = list(range(len(b) + 1))
    for i in range(1, len(a) + 1):
        prev, dp[0] = dp[0], i
        for j in range(1, len(b) + 1):
            cur = dp[j]
            dp[j] = min(dp[j] + 1, dp[j - 1] + 1, prev + (a[i - 1] != b[j - 1]))
            prev = cur
    return dp[len(b)]


def cmd_eval(args):
    import numpy as np
    import onnxruntime as ort

    data = os.path.abspath(args.dataset)
    pairs = []
    for line in _read_lines(os.path.join(data, args.label_file)):
        parts = line.split("\t")
        if len(parts) >= 2 and parts[1].strip():
            pairs.append((parts[0], parts[1]))
    if not pairs:
        sys.exit("[eval] 验证集为空: %s" % os.path.join(data, args.label_file))

    def run(name, onnx_path, dict_path):
        chars = _load_dict(dict_path)
        sess = ort.InferenceSession(onnx_path, providers=["CPUExecutionProvider"])
        iname = sess.get_inputs()[0].name
        exact, t_err, t_len, vocab = 0, 0, 0, 0
        for img_rel, label in pairs:
            x = _prep(os.path.join(data, img_rel), args.height, args.w_min)
            logits = sess.run(None, {iname: x})[0]
            vocab = logits.shape[-1]
            pred = _ctc_decode(logits, chars)
            exact += int(pred == label)
            t_err += _edit_distance(pred, label)
            t_len += max(1, len(label))
        print("[eval] %-12s vocab=%d n=%d exact=%.3f cer=%.4f"
              % (name, vocab, len(pairs), exact / len(pairs), t_err / t_len))

    if not args.skip_old:
        run("old", args.old_model, args.old_dict)
    run("new", args.new_model, args.new_dict)


def main():
    ap = argparse.ArgumentParser(description="rec 数据集构建 / 模型对比")
    sub = ap.add_subparsers(dest="cmd", required=True)

    b = sub.add_parser("build", help="合并多批行裁图并拆分 train/val")
    b.add_argument("--batches", required=True, help="分号分隔的批次目录，如 output/rec-train;output/rec-train-b2")
    b.add_argument("--out", required=True, help="输出 dataset 目录")
    b.add_argument("--val-ratio", type=float, default=0.1)
    b.add_argument("--seed", type=int, default=20261128)
    b.set_defaults(func=cmd_build)

    e = sub.add_parser("eval", help="同一验证集对比新旧 rec 模型")
    e.add_argument("--dataset", required=True)
    e.add_argument("--label-file", default="val.txt")
    e.add_argument("--old-model", required=True)
    e.add_argument("--old-dict", required=True)
    e.add_argument("--new-model", required=True)
    e.add_argument("--new-dict", required=True)
    e.add_argument("--height", type=int, default=48)
    e.add_argument("--w-min", type=int, default=320)
    e.add_argument("--skip-old", action="store_true", help="只评新模型")
    e.set_defaults(func=cmd_eval)

    args = ap.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
