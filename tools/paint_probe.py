#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""探针 4：涂色时**彩度按比例对齐彩页**，而不是所有像素给同一个彩度。

## 问题

`HueRef.paintRow` 现在是：高彩像素的色度向量**整个换成** ref 的向量。
于是每个被涂的像素都拿到**同一个彩度** `|ref|`。实测第 20 页：

| | 色相 | 彩度 | 亮度 |
|---|---|---|---|
| 彩页头发 | 330° | **0.129** | 163 |
| 本页头发（模型） | 138° | 0.166 | 175 |
| 换色后（现状） | 330° | **0.173** | 175 |

两个毛病：
1. **艳了 34%**。`refFrom` 取的是高彩像素的**加权均值**，被最艳的藏青腰带
   (0.225) 拉高，而彩页头发本身只有 0.129。用户看到的是"比彩页更蓝更艳"。
2. **把层次压平了**。模型给的头发有 0.15~0.19 的明暗彩度变化，全换成同一个值之后
   一撮头发变成一块平涂的蓝。

## 改法

只换**方向**（色相 = 彩页的），长度**按比例**缩放：

    targetCh = refHiCh × (本像素 ch / 本页高彩区平均 ch)

`refHiCh` 用彩页**高彩段（0.10~0.16）的均值**（0.125），不用极彩段的 0.225 ——
头发就在高彩段，极彩段是腰带/帽饰。

用法:
  python tools/paint_probe.py --cbz book.cbz --color 01.webp --page 20.webp
"""
import argparse
import io
import os
import sys
import zipfile

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")
OUT = os.path.join(HERE, "paint_probe_out")

Y_MIN, Y_MAX = 40, 250
HI_LO, HI_HI = 0.10, 0.16        # 彩页"高彩段"：头发在这一段
GATE_REL, GATE_MIN, GATE_MAX = 0.50, 0.10, 0.12
GATE_SPAN = 0.02


def round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def ycc(rgb01):
    r, g, b = rgb01[..., 0], rgb01[..., 1], rgb01[..., 2]
    y = (0.299 * r + 0.587 * g + 0.114 * b) * 255.0
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return y, cb, cr, np.hypot(cb, cr)


def to_rgb(y, cb, cr):
    r = y + 1.402 * cr * 255.0
    g = y - 0.344136 * cb * 255.0 - 0.714136 * cr * 255.0
    b = y + 1.772 * cb * 255.0
    return np.clip(np.stack([r, g, b], -1) + 0.5, 0, 255).astype(np.uint8)


def run(sess, gray, cap):
    w, h = gray.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = round32(w * s), round32(h * s)
    g = np.asarray(gray.resize((tw, th), Image.LANCZOS), np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    im = Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")
    return im.resize(gray.size, Image.LANCZOS)


def ref_profile(rgb01):
    """彩页：高彩段的方向 + 平均彩度（头发就在这一段）。"""
    y, cb, cr, ch = ycc(rgb01)
    ok = (y >= Y_MIN) & (y <= Y_MAX)
    band = ok & (ch >= HI_LO) & (ch < HI_HI)
    w = ch[band]
    s = w.sum()
    dcb = float((cb[band] * w).sum() / s)
    dcr = float((cr[band] * w).sum() / s)
    mag = float(np.hypot(dcb, dcr))
    # 单位方向 + 该段平均彩度
    return dcb / mag, dcr / mag, float(w.mean()), mag


def page_profile(cb, cr, ch, y):
    """本页：高彩段平均彩度（用来做比例缩放）。"""
    band = (y >= Y_MIN) & (y <= Y_MAX) & (ch >= HI_LO) & (ch < HI_HI)
    if band.sum() < 200:
        band = (y >= Y_MIN) & (y <= Y_MAX) & (ch >= GATE_MIN)
    return float(ch[band].mean()) if band.sum() else 0.15


def paint(cb, cr, ch, y, lo, ucb, ucr, ref_ch, page_ch, keep_ratio=True, cap=False):
    span = GATE_SPAN
    t = np.clip((ch - lo) / span, 0.0, 1.0)
    t = t * t * (3 - 2 * t)
    t = np.where(ch > lo, t, 0.0)
    if keep_ratio:
        ratio = np.clip(ch / max(1e-6, page_ch), 0.0, 1.0 if cap else 9.0)
        target = ref_ch * ratio
    else:
        target = np.full_like(ch, ref_ch)
    target = np.clip(target, 0.0, 0.22)
    ncb = cb * (1 - t) + ucb * target * t
    ncr = cr * (1 - t) + ucr * target * t
    return ncb, ncr, int((t > 0).sum())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cbz", default="")
    ap.add_argument("--cap", type=int, default=512)
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

    def load(spec):
        if args.cbz:
            with zipfile.ZipFile(args.cbz) as z:
                return Image.open(io.BytesIO(z.read(spec))).convert("RGB")
        return Image.open(spec).convert("RGB")

    ref = load(args.color)
    page = load(args.page)
    gray = page.convert("L")

    out = run(sess, gray, args.cap)
    y0, _, _, _ = ycc(np.asarray(gray.convert("RGB"), np.float32) / 255.0)
    _, cb, cr, ch = ycc(np.asarray(out, np.float32) / 255.0)

    ucb, ucr, ref_ch, ref_mag = ref_profile(np.asarray(ref, np.float32) / 255.0)
    page_ch = page_profile(cb, cr, ch, y0)
    p99 = float(np.percentile(ch[(y0 >= Y_MIN) & (y0 <= Y_MAX)], 99))
    lo = min(max(GATE_REL * p99, GATE_MIN), GATE_MAX)
    print("彩页高彩段：方向(%.3f, %.3f) 平均彩度 %.3f （加权均值 %.3f）"
          % (ucb, ucr, ref_ch, ref_mag))
    print("本页高彩段平均彩度 %.3f   p99 %.3f   闸门 %.3f" % (page_ch, p99, lo))

    tiles = [("A 无处理", Image.fromarray(to_rgb(y0, cb, cr), "RGB"))]
    for name, ratio, target_ch, cap in (
        ("B 现状(定彩度=ref均值)", False, ref_mag, False),
        ("C 比例彩度→高彩段均值", True, ref_ch, False),
        ("D 比例彩度+封顶", True, ref_ch, True),
    ):
        ncb, ncr, n = paint(cb, cr, ch, y0, lo, ucb, ucr, target_ch, page_ch, ratio, cap)
        print("%-24s 涂 %d px" % (name, n))
        tiles.append((name, Image.fromarray(to_rgb(y0, ncb, ncr), "RGB")))

    for name, im in tiles:
        im.save(os.path.join(OUT, "%s.png" % name.split()[0]))

    tw = 300
    s = tw / float(page.width)
    th = int(page.height * s)
    cv = Image.new("RGB", (tw * (len(tiles) + 1) + 8 * (len(tiles) + 2), th + 30), "white")
    dr = ImageDraw.Draw(cv)
    x = 8
    cv.paste(ref.resize((tw, th), Image.LANCZOS), (x, 22)); dr.text((x, 6), "REF", fill=(0, 0, 0))
    x += tw + 8
    for name, im in tiles:
        cv.paste(im.resize((tw, th), Image.LANCZOS), (x, 22)); dr.text((x, 6), name, fill=(0, 0, 0))
        x += tw + 8
    cv.save(os.path.join(OUT, "compare.png"))
    print("\n对比：%s" % os.path.join(OUT, "compare.png"))
    return 0


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    sys.exit(main())
