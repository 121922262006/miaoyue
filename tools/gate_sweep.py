#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""校准闸门扫描：`lo` 取多少，才只涂头发不涂皮肤。

## 为什么要扫

0.13.52 的闸门是 `clamp(0.5 × 本页彩度 p99, GATE_MIN, GATE_MAX)`，
而 `GATE_MIN=0.10 / GATE_MAX=0.12` —— 两个都**低于** `HI_LO=0.13`。
也就是说这个闸门**永远比"只覆盖头发"的经验值更松**，必然把一部分皮肤卷进来。

真机截图（`docs/screenshots/彩页校准-真机-第20页-0.13.52.png`）上看到的就是：
头发蓝了、格裙蓝了，但**脸和腿也发淡蓝**，而荷叶边还是粉的 ——
一半冷一半暖，比不校准更难看。

这个工具把同一页按不同 `lo` 涂一遍，出**脸部特写**并排图，肉眼挑一个。
数字（各区域彩度分位数）只作参考：本页皮肤 p50 在 0.06~0.10、
头发 p50 在 0.15~0.18，中间只有 ~0.05 的缝，必须看图确认。

用法:
  python tools/gate_sweep.py --color color01.png --page raw20.png
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from color_gap import compose_keep_luma, colorize, ycc  # noqa: E402
import hue_ref  # noqa: E402

GATES = [0.10, 0.12, 0.14, 0.16, 0.20]
SPAN = 0.02


def paint(img, ref_img, lo, span=SPAN):
    ref = hue_ref.ref_chroma_vec(np.asarray(ref_img))
    if ref is None:
        return img, 0
    ref_cb, ref_cr = ref
    hist = hue_ref.hue_hist(img, lo)
    peak = hue_ref.band_peak(hist) if hist is not None else None
    if peak is None:
        return img, 0
    center, width, _ = peak
    out = hue_ref.paint_band(img, ref_cb, ref_cr, center, width, lo=lo, hi=lo + span)
    # 统计涂了多少
    a0 = np.asarray(img, np.float32) / 255.0
    a1 = np.asarray(out, np.float32) / 255.0
    n = int((np.abs(a1 - a0).max(axis=2) > 0.5).sum())
    return out, n


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--out", default=os.path.join(HERE, "colorize_out", "gate_sweep"))
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(
        os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx"),
        providers=["CPUExecutionProvider"],
    )
    gray = Image.open(args.page).convert("L")
    ref = Image.open(args.color).convert("RGB")
    raw, _ = colorize(sess, gray, cap=args.cap)
    base = compose_keep_luma(gray, raw)

    os.makedirs(args.out, exist_ok=True)
    base.save(os.path.join(args.out, "lo_none.png"))

    w, h = base.size
    face = (int(w * 0.30), int(h * 0.08), int(w * 0.60), int(h * 0.30))
    for lo in GATES:
        out, n = paint(base, ref, lo)
        im = Image.fromarray(np.clip(out, 0, 255).astype(np.uint8), "RGB")
        im.save(os.path.join(args.out, "lo_%03d.png" % round(lo * 100)))
        print("lo=%.2f 涂色像素 %d (%.1f%%)" % (lo, n, 100.0 * n / (w * h)))

    # 脸部特写并排
    items = [("原色", base)] + [
        ("lo=%.2f" % lo, Image.open(os.path.join(args.out, "lo_%03d.png" % round(lo * 100))))
        for lo in GATES
    ]
    crops = [(n, im.crop(face)) for n, im in items]
    cw, chh = crops[0][1].size
    sheet = Image.new("RGB", (cw * len(crops), chh), (255, 255, 255))
    for i, (_, c) in enumerate(crops):
        sheet.paste(c, (i * cw, 0))
    sheet.save(os.path.join(args.out, "faces.png"))
    print("已写", args.out)


if __name__ == "__main__":
    main()
