#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用「纹理」而不是「彩度」区分皮肤和头发。

## 为什么必须换判据

`gate_sweep.py` 扫出来的事实（`gate_legs.png` 一眼可见）：
  - 皮肤（大腿一大片平涂）彩度 **0.13~0.16**
  - 头发彩度 **0.18~0.42**
  - 两者**区间重叠**，而且皮肤的下沿就压在 0.13 上。

所以任何"彩度 ≥ lo 就涂"的闸门，要么漏掉头发、要么把腿涂成蓝色 ——
0.13.51 的校准在真机上就是后者（腿是蓝的）。这条路没有可用参数。

## 换成什么

皮肤在这张图上是**平涂**：局部亮度标准差极小（只有网点/阴影）。
头发有发丝线、荷叶边有褶皱线、格裙有格子 —— **局部方差都大**。

所以判据改成「彩度够高 **且** 局部不平」：
    mask = (chroma ≥ lo) & (localStd(Y, 7×7) ≥ T)

这条判据对**整页调色**是成立的：它把"人脸/手脚"排除在外，而把
头发 + 衣服 + 裙摆一起涂成彩页的色 —— 这恰好是用户想要的
"整页配色向彩页靠"，而不是"头发蓝了、其余还是暖粉"。

## 输出

  <out>/mask.png    掩码（白=会涂）
  <out>/tex_XX.png  不同 T 的结果
  <out>/sheet.png   T 扫描并排

用法:
  python tools/texture_mask.py --color color01.png --page raw20.png
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from color_gap import compose_keep_luma, colorize, ycc  # noqa: E402
import hue_ref  # noqa: E402

TS = [0, 4, 8, 12, 20]


def local_std(y, k):
    """k×k 局部标准差（积分图，O(N)）。y 为 0..255 浮点。"""
    h, w = y.shape
    r = k // 2
    p = np.zeros((h + 1, w + 1), np.float64)
    p2 = np.zeros((h + 1, w + 1), np.float64)
    p[1:, 1:] = y.cumsum(0).cumsum(1)
    p2[1:, 1:] = (y * y).cumsum(0).cumsum(1)
    ys = np.arange(h)
    xs = np.arange(w)
    y0 = np.clip(ys - r, 0, h)
    y1 = np.clip(ys + r + 1, 0, h)
    x0 = np.clip(xs - r, 0, w)
    x1 = np.clip(xs + r + 1, 0, w)
    S = p[y1][:, x1] - p[y0][:, x1] - p[y1][:, x0] + p[y0][:, x0]
    S2 = p2[y1][:, x1] - p2[y0][:, x1] - p2[y1][:, x0] + p2[y0][:, x0]
    n = ((y1 - y0)[:, None] * (x1 - x0)[None, :]).astype(np.float64)
    mean = S / n
    var = np.maximum(S2 / n - mean * mean, 0.0)
    return np.sqrt(var)


def paint_with_mask(img, ref_img, lo, mask):
    """彩度闸 × 纹理掩码，涂成彩页色度。"""
    a = np.asarray(img, np.float32) / 255.0
    y, cb, cr, ch = ycc(a)
    ref = hue_ref.ref_chroma_vec(np.asarray(ref_img))
    if ref is None:
        return img
    tcb, tcr = ref
    t = np.clip((ch - lo) / 0.04, 0, 1)
    w = t * t * (3 - 2 * t) * mask
    ncb = cb * (1 - w) + tcb * w
    ncr = cr * (1 - w) + tcr * w
    r = y * 255 + 1.402 * ncr * 255
    g = y * 255 - 0.344136 * ncb * 255 - 0.714136 * ncr * 255
    b = y * 255 + 1.772 * ncb * 255
    rgb = np.stack([r, g, b], -1)
    return Image.fromarray(np.clip(rgb + 0.5, 0, 255).astype(np.uint8), "RGB")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--lo", type=float, default=0.10)
    ap.add_argument("--out", default=os.path.join(HERE, "colorize_out", "tex_mask"))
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

    a = np.asarray(base, np.float32) / 255.0
    y, _, _, ch = ycc(a)
    std = local_std(y, 7)
    print("局部标准差：p10 %.1f p50 %.1f p90 %.1f p99 %.1f"
          % tuple(np.percentile(std, [10, 50, 90, 99])))

    os.makedirs(args.out, exist_ok=True)
    outs = []
    for T in TS:
        m = ((ch >= args.lo) & (std >= T)).astype(np.float32)
        # 掩码做一次开运算（去孤立点）+ 闭运算（补发丝空隙）
        mi = Image.fromarray((m * 255).astype(np.uint8), "L")
        mi = mi.filter(ImageFilter.MinFilter(3)).filter(ImageFilter.MaxFilter(5))
        mi = mi.filter(ImageFilter.MaxFilter(3)).filter(ImageFilter.MinFilter(3))
        mm = np.asarray(mi, np.float32) / 255.0
        if T == 8:
            mi.save(os.path.join(args.out, "mask.png"))
        out = paint_with_mask(base, ref, args.lo, mm)
        out.save(os.path.join(args.out, "tex_%02d.png" % T))
        print("T=%2d 涂色像素 %.1f%%" % (T, 100.0 * float(mm.mean())))
        outs.append(("T=%d" % T, out))

    W = 340
    sc = [im.resize((W, int(im.height * W / im.width)), Image.LANCZOS) for _, im in outs]
    sheet = Image.new("RGB", (W * (len(sc) + 1), max(i.height for i in sc)), (255, 255, 255))
    sheet.paste(base.resize((W, int(base.height * W / base.width)), Image.LANCZOS), (0, 0))
    for i, im in enumerate(sc):
        sheet.paste(im, ((i + 1) * W, 0))
    sheet.save(os.path.join(args.out, "sheet.png"))
    print("已写", args.out)


if __name__ == "__main__":
    main()
