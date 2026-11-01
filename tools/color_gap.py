#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""彩页 vs 黑白页上色结果的**配色差距**量化。

## 为什么需要这个工具

用户原话：「第20页的上色跟第一页彩页差距过大」。
上一轮（0.13.51/0.13.52）只做了"高彩区换色相"——头发变蓝了，但**整页的偏色没管**。
肉眼看到的是"粉紫一片"，而工具只报了"涂了 9.5% 的像素"。

要修就得先知道差距落在哪个**彩度层**：
  - 低彩（C<0.04）：白纸、浅色衬衫、气液泡
  - 中彩（0.04~0.10）：皮肤、浅色裙摆、玫瑰
  - 高彩（0.10~0.16）：头发、格裙
  - 极彩（>0.16）：饱和的衣服/发色

分层看"平均色相 + 平均彩度"，才知道该动哪一层、动多少。

## 口径

- YCbCr 与 `tools/hue_ref.py` / `HueRef.kt` **完全一致**：
  `Cb+ = 0°（蓝）、Cr+ = 90°（红）、Cb− = 180°（黄）、Cr− = 270°（青）`
- 色相用**彩度加权**的圆均值（低彩像素不该拉走方向）
- 上色结果按 App 的 `composeKeepLuma` 合成：**亮度取原图，色度取模型**

用法:
  python tools/color_gap.py --color 彩页.png --page 黑白页.png
  python tools/color_gap.py --color 01.webp --page 20.webp --cbz book.cbz
"""
import argparse
import io
import os
import sys
import zipfile

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")

# 彩度分层（±0.5 归一化口径，和 HueRef 一致）
LAYERS = [
    ("低彩", 0.00, 0.04),
    ("中彩", 0.04, 0.10),
    ("高彩", 0.10, 0.16),
    ("极彩", 0.16, 9.99),
]
Y_MIN, Y_MAX = 40, 250          # 与 HueRef 的 p99 口径一致：只统计"非纸非黑"


def ycc(rgb01):
    """rgb01: HxWx3 float 0..1 -> (Y 0..255, Cb, Cr, chroma)。"""
    a = rgb01
    r, g, b = a[..., 0], a[..., 1], a[..., 2]
    y = (0.299 * r + 0.587 * g + 0.114 * b) * 255.0
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return y, cb, cr, np.hypot(cb, cr)


def layer_stats(rgb01):
    y, cb, cr, ch = ycc(rgb01)
    ok = (y >= Y_MIN) & (y <= Y_MAX)
    n_all = int(ok.sum())
    rows = []
    for name, lo, hi in LAYERS:
        m = ok & (ch >= lo) & (ch < hi)
        n = int(m.sum())
        if n == 0:
            rows.append((name, lo, hi, 0, 0.0, 0.0, 0.0, ""))
            continue
        w = ch[m].astype(np.float64)
        s = w.sum()
        if s <= 0:
            rows.append((name, lo, hi, n, 0.0, 0.0, 0.0, ""))
            continue
        mcb = float((cb[m] * w).sum() / s)
        mcr = float((cr[m] * w).sum() / s)
        deg = np.degrees(np.arctan2(mcr, mcb)) % 360.0
        mean_ch = float(ch[m].mean())
        # 该层最集中的 3 个色相桶（15° 一格）
        idx = ((np.degrees(np.arctan2(cr[m], cb[m])) % 360.0) / 15).astype(int) % 24
        hist = np.bincount(idx, weights=w, minlength=24)
        top = np.argsort(-hist)[:3]
        tops = " ".join("%d°:%.0f%%" % (i * 15, 100 * hist[i] / hist.sum())
                        for i in top if hist[i] > 0)
        rows.append((name, lo, hi, n, 100.0 * n / max(1, n_all), deg, mean_ch, tops))
    return rows, n_all


def compose_keep_luma(gray_img, out_rgb):
    """App 的 composeKeepLuma：亮度取原图，色度取模型（±0.5 口径）。"""
    y0, _, _, _ = ycc(np.asarray(gray_img.convert("RGB"), np.float32) / 255.0)
    _, cb, cr, _ = ycc(np.asarray(out_rgb, np.float32) / 255.0)
    r = y0 + 1.402 * cr * 255.0
    g = y0 - 0.344136 * cb * 255.0 - 0.714136 * cr * 255.0
    b = y0 + 1.772 * cb * 255.0
    rgb = np.stack([r, g, b], -1)
    return Image.fromarray(np.clip(rgb + 0.5, 0, 255).astype(np.uint8), "RGB")


def round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def colorize(sess, gray_img, cap=512):
    w, h = gray_img.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = round32(w * s), round32(h * s)
    g = np.asarray(gray_img.resize((tw, th), Image.LANCZOS), np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    im = Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")
    return im.resize(gray_img.size, Image.LANCZOS), (tw, th)


def load_any(spec, cbz):
    """spec 可以是文件路径，也可以是 cbz 里的条目名。"""
    if cbz:
        with zipfile.ZipFile(cbz) as z:
            return Image.open(io.BytesIO(z.read(spec))).convert("RGB")
    return Image.open(spec).convert("RGB")


def table(title, rows):
    print("\n== %s ==" % title)
    print("%-6s %-12s %7s %7s %8s  %s" % ("层", "彩度区间", "占比%", "平均色相", "平均彩度", "主峰(加权)"))
    for name, lo, hi, n, pct, deg, mch, tops in rows:
        print("%-6s %-12s %7.1f %7.1f %8.3f  %s"
              % (name, "%.2f~%.2f" % (lo, min(hi, 0.99)), pct, deg, mch, tops))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True, help="彩页（文件路径或 cbz 内条目）")
    ap.add_argument("--page", required=True, help="黑白页（文件路径或 cbz 内条目）")
    ap.add_argument("--cbz", default="", help="两者都在这个 cbz 里时给出")
    ap.add_argument("--cap", type=int, default=512, help="推理长边上限（App 是 512）")
    ap.add_argument("--out", default=os.path.join(HERE, "color_gap_out"))
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    if not os.path.exists(MODEL):
        print("缺模型：%s" % MODEL)
        return 1
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

    ref = load_any(args.color, args.cbz)
    page = load_any(args.page, args.cbz)
    print("彩页 %s  黑白页 %s" % (ref.size, page.size))

    gray = page.convert("L")
    raw, (tw, th) = colorize(sess, gray, args.cap)
    composed = compose_keep_luma(gray, raw)

    os.makedirs(args.out, exist_ok=True)
    composed.save(os.path.join(args.out, "composed.png"))
    raw.save(os.path.join(args.out, "raw.png"))

    ref_rows, _ = layer_stats(np.asarray(ref, np.float32) / 255.0)
    out_rows, _ = layer_stats(np.asarray(composed, np.float32) / 255.0)
    table("彩页（目标）", ref_rows)
    table("本页上色结果（composeKeepLuma，推理 %dx%d）" % (tw, th), out_rows)

    print("\n== 逐层差距 ==")
    print("%-6s %10s %10s %10s %10s" % ("层", "色相差°", "彩度比", "参考色相", "本页色相"))
    for (n1, _, _, _, p1, d1, c1, _), (n2, _, _, _, p2, d2, c2, _) in zip(ref_rows, out_rows):
        if p1 < 0.5 or p2 < 0.5:
            print("%-6s %10s %10s %10.1f %10.1f   (样本太少，跳过)" % (n1, "-", "-", d1, d2))
            continue
        dd = (d2 - d1 + 180) % 360 - 180
        ratio = (c2 / c1) if c1 > 1e-6 else 0.0
        print("%-6s %10.1f %10.2f %10.1f %10.1f" % (n1, dd, ratio, d1, d2))

    print("\n输出：%s" % args.out)
    return 0


if __name__ == "__main__":
    sys.exit(main())
