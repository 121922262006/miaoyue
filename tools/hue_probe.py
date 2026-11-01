#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""探针：把彩页和黑白页的**高彩像素色相直方图**并排打出来。

`hue_ref.py` 用「一个加权圆均值」概括整页高彩区，那是把多峰压成单峰。
本探针不压：24 个 15° 的桶，直接看峰在哪、有几个、各占多少。

## 想看什么

1. 彩页（作者真彩）的高彩峰在哪 —— 这是**目标**。
2. 黑白页（模型猜的）的高彩峰在哪 —— 这是**现状**。
3. 两边的**肤色**峰是否重合 —— 重合才说明"只动发色/衣服色、不动皮肤"可行。

## 输出

每个桶一行：`桶中心角  权重条  占比`。权重按彩度加权（彩度高才是"真颜色"，
低彩度的灰边不参与决策）。
"""
import argparse
import glob
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import colorize_quality_eval as Q  # noqa: E402
import paper_cc as PC  # noqa: E402
import paper_eval as P  # noqa: E402

BINS = 24
HI_LO = 0.13


def ycc_of(rgb):
    """★ 彩度口径必须和 `hue_ref.py` 一致：rgb 先 /255 再进 `C.ycc`，
    这样 Cb/Cr 落在 ±0.5，`HI_LO = 0.13` 才是同一个意思。
    （`C.ycc` 只返回 3 个值，彩度要自己 `hypot`。）"""
    a = np.asarray(rgb, np.float32) / 255.0
    y, cb, cr = C.ycc(a)
    return y, cb, cr, np.hypot(cb, cr)


def hue_hist(rgb, lo=HI_LO, bins=BINS, chroma_w=True):
    """高彩像素的色相直方图（按彩度加权），返回 (hist, 高彩占比, 平均彩度)。"""
    _, cb, cr, ch = ycc_of(rgb)
    m = ch >= lo
    if m.sum() < 200:
        return None, 0.0, 0.0
    ang = np.arctan2(cr[m], cb[m])
    deg = (np.degrees(ang) + 360.0) % 360.0
    w = ch[m] if chroma_w else np.ones_like(ch[m])
    h, _ = np.histogram(deg, bins=bins, range=(0, 360), weights=w)
    s = h.sum()
    return (h / s if s > 0 else h), float(m.mean()), float(ch[m].mean())


def show(tag, hist, frac, chmean):
    if hist is None:
        print("%-14s  高彩像素太少，跳过" % tag)
        return
    print("%-14s  高彩占比 %.1f%%   平均彩度 %.3f" % (tag, 100 * frac, chmean))
    mx = hist.max() if hist.max() > 0 else 1.0
    for i, v in enumerate(hist):
        c = (i + 0.5) * 360.0 / BINS
        bar = "#" * int(round(46 * v / mx))
        print("   %5.0f°  %-46s %5.1f%%" % (c, bar, 100 * v))
    print()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--ref", default="01,67,68,69")
    ap.add_argument("--pages", default="", help="黑白页，逗号分隔子串；空则取前 N 页")
    ap.add_argument("--limit", type=int, default=6)
    ap.add_argument("--cache", default="")
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--lo", type=float, default=HI_LO)
    ap.add_argument("--raw", action="store_true",
                    help="黑白页看模型原始输出（不经过纸白保护/导向滤波），否则看 base 合成")
    args = ap.parse_args()

    files = sorted(glob.glob(os.path.join(args.dir, "*")))
    files = [f for f in files if f.lower().endswith((".png", ".jpg", ".jpeg", ".webp"))]
    refs = [f for f in files if any(k in os.path.basename(f) for k in args.ref.split(","))]
    if not refs:
        raise SystemExit("找不到彩页")

    print("=" * 74)
    print("一、彩页（作者真彩）—— 这是目标")
    print("=" * 74)
    ref_hist = []
    for f in refs:
        h, fr, cm = hue_hist(Image.open(f).convert("RGB"), args.lo)
        show(os.path.basename(f), h, fr, cm)
        if h is not None:
            ref_hist.append(h)
    if ref_hist:
        agg = np.mean(ref_hist, axis=0)
        show("彩页合计", agg, 1.0, 0.0)
        top = np.argsort(agg)[::-1][:3]
        print("彩页前三个峰：%s" % ", ".join(
            "%.0f°(%.0f%%)" % ((i + 0.5) * 360.0 / BINS, 100 * agg[i]) for i in top))
        print()

    print("=" * 74)
    print("二、黑白页（模型输出）—— 这是现状")
    print("=" * 74)
    todo = [f for f in files if f not in refs]
    if args.pages:
        keys = args.pages.split(",")
        todo = [f for f in todo if any(k in os.path.basename(f) for k in keys)]
    todo = todo[:args.limit]

    import onnxruntime as ort
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
    data = P.infer_all(sess, todo, args.cap, args.cache or None)

    for d in data:
        if args.raw:
            rgb = Q.recombine(d["y"], d["cbl"], d["crl"])
        else:
            p = PC.prepare(d, 246 / 255.0)
            rgb, _ = PC.compose(p, "base", gray=d["gray"])
        h, fr, cm = hue_hist(rgb, args.lo)
        show(d["name"], h, fr, cm)


if __name__ == "__main__":
    main()
