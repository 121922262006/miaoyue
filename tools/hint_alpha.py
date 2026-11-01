#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""色彩提示**强度**扫描：找出「能拉近彩页配色，又不把脸涂蓝」的提示力度。

## 为什么这是最后一个没试过的方向

前几轮的结论（都有实测）：
  - 无提示：整页 113~144° 暖橙，彩页 327~344° 冷蓝紫 —— 差 160° 以上。
  - 全强度提示（`hint_probe.py` B/C/D）：色相数字全对（326~338°），
    但**肉眼整页蒙一层蓝，脸也蓝**。
  - 双提示（`hint_probe2.py` E/F）：掩码空间分割不可靠，头发掩码吞掉手臂。
  - 白平衡（`wb_probe.py`）：纸色差 |Δ|=0.0158，量级太小。
  - 后处理按色相改（0.13.51/52）：皮肤与衣服的色相/彩度**完全重合**，无解。

**没试过的**：提示通道的**强度**。前几轮全是"给满"（α=1），
模型是 0/1 二值的条件输入，满提示 = 强条件 = 整页服从。
但在**色度空间**里插值（把提示色往灰里推）是连续的：

    hint_rgb(α) = 0.5 + α · (ref_rgb − 0.5)        # α=0 等价于"无提示"
    ch = (hint_rgb − 0.5) / 0.5 = α · ch_full

掩码保持 1（训练分布内），只缩放色度幅度 —— 这是唯一一个
既连续、又不引入分布外输入（mask=α 那种）的插值方式。

## 判据

1. **数字**：高彩区色相是否往 328° 靠；
2. **眼睛**：脸还是不是肤色、纸还是不是白、头发是否自然（不是"整片蓝"）。

第 2 条才是用户的原话（"差距过大"），第 1 条只是辅助 —— 前几轮的教训
就是数字对了但画面废了。

用法:
  python tools/hint_alpha.py --color color01.png --page raw20.png
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from color_gap import compose_keep_luma, ycc  # noqa: E402
import hue_ref  # noqa: E402

ALPHAS = [0.0, 0.2, 0.4, 0.6, 0.8, 1.0]


def round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def ref_rgb01(color_img):
    """彩页高彩像素的彩度加权 RGB 均值 —— 与 PaletteStore.refColorFrom 同口径。"""
    a = np.asarray(color_img, np.float32) / 255.0
    y, _, _, ch = ycc(a)
    m = (ch >= 0.13) & (y >= 40) & (y <= 250)
    if m.sum() < 200:
        return None
    w = ch[m]
    return tuple(float((a[..., i][m] * w).sum() / w.sum()) for i in range(3))


def run(sess, gray, cap, hint_rgb=None, alpha=0.0):
    w, h = gray.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = round32(w * s), round32(h * s)
    g = np.asarray(gray.resize((tw, th), Image.LANCZOS), np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g
    if hint_rgb is not None and alpha > 0:
        c = 0.5 + alpha * (np.array(hint_rgb, np.float32) - 0.5)
        ch = (c - 0.5) / 0.5
        inp[0, 1:4] = ch[:, None, None]
        inp[0, 4] = 1.0
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    im = Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")
    return im.resize(gray.size, Image.LANCZOS), (tw, th)


def page_stats(img):
    """(高彩区色相, 高彩占比, 中彩区色相, 全页平均彩度, 纸的彩度)。"""
    a = np.asarray(img, np.float32) / 255.0
    y, cb, cr, ch = ycc(a)
    deg = (np.degrees(np.arctan2(cr, cb)) + 360.0) % 360.0
    ok = (y >= 40) & (y <= 250)

    def wmean(mask):
        m = mask & ok
        if m.sum() < 200:
            return float("nan")
        w = ch[m].astype(np.float64)
        s = w.sum()
        if s <= 0:
            return float("nan")
        return float(np.degrees(np.arctan2((cr[m] * w).sum() / s,
                                           (cb[m] * w).sum() / s)) % 360.0)

    hi = ch >= 0.13
    mid = (ch >= 0.05) & (ch < 0.10)
    paper = (y >= 200) & (ch < 0.04)
    return dict(
        hi_deg=wmean(hi), hi_frac=float((hi & ok).mean()),
        mid_deg=wmean(mid),
        mean_ch=float(ch[ok].mean()) if ok.any() else 0.0,
        paper_ch=float(ch[paper].mean()) if paper.any() else 0.0,
    )


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--out", default=os.path.join(HERE, "colorize_out", "hint_alpha"))
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(
        os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx"),
        providers=["CPUExecutionProvider"],
    )

    gray = Image.open(args.page).convert("L")
    ref = Image.open(args.color).convert("RGB")
    hint = ref_rgb01(ref)
    if hint is None:
        print("彩页里找不到足够的高彩像素")
        return
    print("彩页基准色 #%02X%02X%02X  (%.3f, %.3f, %.3f)"
          % (round(hint[0] * 255), round(hint[1] * 255), round(hint[2] * 255), *hint))
    rs = page_stats(ref)
    print("彩页    高彩 %.0f° (%.1f%%)  中彩 %.0f°  平均彩度 %.3f  纸彩度 %.3f"
          % (rs["hi_deg"], 100 * rs["hi_frac"], rs["mid_deg"], rs["mean_ch"], rs["paper_ch"]))

    os.makedirs(args.out, exist_ok=True)
    thumbs = []
    for a in ALPHAS:
        raw, (tw, th) = run(sess, gray, args.cap, hint, a)
        comp = compose_keep_luma(gray, raw)
        comp.save(os.path.join(args.out, "a%02d.png" % round(a * 100)))
        st = page_stats(comp)
        print("α=%.1f  高彩 %.0f° (%.1f%%)  中彩 %.0f°  平均彩度 %.3f  纸彩度 %.3f"
              % (a, st["hi_deg"], 100 * st["hi_frac"], st["mid_deg"],
                 st["mean_ch"], st["paper_ch"]))
        thumbs.append(("a=%.1f" % a, comp))

    # 拼一张横向总览，缩到 300 宽
    tw_ = 300
    scaled = [(n, im.resize((tw_, int(im.height * tw_ / im.width)), Image.LANCZOS))
              for n, im in thumbs]
    W = tw_ * len(scaled)
    H = max(im.height for _, im in scaled)
    sheet = Image.new("RGB", (W, H), (255, 255, 255))
    for i, (_, im) in enumerate(scaled):
        sheet.paste(im, (i * tw_, 0))
    sheet.save(os.path.join(args.out, "sheet.png"))
    print("已写", args.out)


if __name__ == "__main__":
    main()
