#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PC 端上色质检 —— 与 app/src/main/java/com/dsh/comic/color/BookQc.kt 同口径复刻。

用途：回答「PC 管线出来的彩色页，能不能达到『不影响正常阅读』」。
输入是 colorize_out/*_sbs.png（左=原图，右=上色结果，同尺寸并排）。

四项物理指标与阈值（照抄 BookQc.kt 头部表格）：
    纸白     原页 g>240 且非肤色区的 |chroma| 中位   <= 10
    暗部     原页 g<80 区的 |chroma| 中位             <= 14
    暗部暖偏 同上区 (Cr-128) 中位                     <= 6
    页边     四边环带内 Y>200 像素的 |chroma| 中位     <= 10

口径对齐：Y/Cb/Cr 用 ITU-R 601-2，与 BookQc 注释里的「PIL convert('YCbCr') 同一口径」一致；
sampling 在长边 512 上做（BookQc.QC_LONG_EDGE）。
"""

import os
import sys
import glob
import math

from PIL import Image

QC_LONG_EDGE = 512
PAPER_TH, DARK_TH, WARM_TH, EDGE_TH = 10.0, 14.0, 6.0, 10.0
MIN_PIX, MIN_RING = 32, 64


def median(vals):
    if not vals:
        return float("nan")
    vals.sort()
    n = len(vals)
    return vals[n // 2] if n % 2 else (vals[n // 2 - 1] + vals[n // 2]) * 0.5


def ycc(r, g, b):
    y = 0.299 * r + 0.587 * g + 0.114 * b
    cb = 128.0 + 0.564 * (b - y)
    cr = 128.0 + 0.713 * (r - y)
    return y, cb, cr


def scale_to(src, long_edge=QC_LONG_EDGE):
    w, h = src.size
    s = long_edge / max(w, h)
    nw, nh = max(2, int(w * s)), max(2, int(h * s))
    return src.resize((nw, nh), Image.LANCZOS)


def qc_pair(src, out):
    """返回 (paper, dark, darkWarm, edge, nPaper, nDark)。"""
    s = scale_to(src)
    o = scale_to(out)
    w, h = s.size
    sp, op = s.load(), o.load()

    ring_w = max(2, min(int(10 * (QC_LONG_EDGE / max(src.size))), w // 4))

    paper, dark, warm, ring_cb, ring_cr = [], [], [], [], []

    for y in range(h):
        for x in range(w):
            sr, sg_, sb = sp[x, y][:3]
            orr, og, ob = op[x, y][:3]

            yy, cb, cr = ycc(orr, og, ob)
            cm = math.hypot(cb - 128.0, cr - 128.0)

            # 原页灰度（PIL convert("L") 同口径）
            sy = 0.299 * sr + 0.587 * sg_ + 0.114 * sb

            if (x < ring_w or y < ring_w or x >= w - ring_w or y >= h - ring_w) and yy > 200.0:
                ring_cb.append(cb)
                ring_cr.append(cr)

            if sy > 240.0:
                skin = 130.0 < cr < 175.0 and 90.0 < cb < 134.0
                if not skin:
                    paper.append(cm)

            if sy < 80.0:
                dark.append(cm)
                warm.append(cr - 128.0)

    edge = math.nan
    if len(ring_cb) >= MIN_RING:
        edge = math.hypot(median(ring_cb) - 128.0, median(ring_cr) - 128.0)

    return (
        median(paper) if len(paper) >= MIN_PIX else math.nan,
        median(dark) if len(dark) >= MIN_PIX else math.nan,
        median(warm) if len(warm) >= MIN_PIX else math.nan,
        edge,
        len(paper),
        len(dark),
    )


def main():
    d = sys.argv[1] if len(sys.argv) > 1 else "colorize_out"
    files = sorted(glob.glob(os.path.join(d, "*_sbs.png")))
    if not files:
        print("没找到 *_sbs.png")
        return 1

    print(f"{'页':12s} {'纸白':>7s} {'暗部':>7s} {'暖偏':>7s} {'页边':>7s}  判定")
    print("-" * 58)
    fails = 0
    counted = 0
    for f in files:
        im = Image.open(f).convert("RGB")
        w, h = im.size
        half = w // 2
        gap = 0
        # sbs 中间通常有 12px 间隔：取两半各让 6px
        if w - half * 2 >= 8:
            gap = (w - half * 2) // 2
        left = im.crop((0, 0, half - gap, h))
        right = im.crop((half + gap, 0, w, h))

        paper, dark, warm, edge, np_, nd = qc_pair(left, right)

        def ok(v, th):
            return math.isnan(v) or v <= th

        bad = []
        if not ok(paper, PAPER_TH):
            bad.append("纸白")
        if not ok(dark, DARK_TH):
            bad.append("暗部")
        if not ok(warm, WARM_TH):
            bad.append("暖偏")
        if not ok(edge, EDGE_TH):
            bad.append("页边")

        name = os.path.basename(f).replace("_sbs.png", "")
        counted += 1
        if bad:
            fails += 1
        verdict = "通过" if not bad else "超标:" + ",".join(bad)

        def fmt(v):
            return "  n/a" if math.isnan(v) else f"{v:7.1f}"

        print(f"{name:12s} {fmt(paper)} {fmt(dark)} {fmt(warm)} {fmt(edge)}  {verdict}")

    print("-" * 58)
    print(f"合计 {counted} 页，不合格 {fails} 页，通过率 {(counted - fails) / counted * 100:.0f}%")
    return 0


if __name__ == "__main__":
    sys.exit(main())
