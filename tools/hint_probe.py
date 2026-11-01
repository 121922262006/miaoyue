#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""探针：模型自带**色彩提示通道**（ch1-3 + ch4 掩码）到底能不能把配色拉到彩页。

## 背景

App 的输入是 `[1,5,H,W]`：ch0 灰度、ch1-3 色彩提示 `((c-0.5)/0.5)`、ch4 提示掩码。
`ColorizeBackend` 里 **ch1~ch4 一直是 0**（见 "无提示 → ch1..ch4 保持 0"），
等于把模型最强的一个能力扔了。

为什么突然需要它：实测第 20 页模型输出，**皮肤(137.8°/0.101)、手腿(127.1°/0.114)、
粉裙摆(127.5°/0.073)、格裙(113.5°/0.100)、头发(137.7°/0.158) 全挤在 113~144°**。
色相和彩度都分不开 → 任何"按色相改色"的后处理都必然要么漏裙摆、要么把脸涂蓝。
0.13.51 的"只改彩度≥0.10"只是**碰巧**护住了皮肤，代价就是"头发蓝了、其余还暖粉"。

所以只能让模型自己重画。本脚本比较几种提示策略，输出并排图供肉眼看。

用法:
  python tools/hint_probe.py --cbz book.cbz --color 01.webp --page 20.webp
"""
import argparse
import io
import os
import sys
import zipfile

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")
OUT = os.path.join(HERE, "hint_probe_out")


def round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def run(sess, gray, cap, hint_rgb=None, hint_mask=None):
    w, h = gray.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = round32(w * s), round32(h * s)
    g = np.asarray(gray.resize((tw, th), Image.LANCZOS), np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g
    if hint_rgb is not None:
        hr = np.asarray(Image.fromarray((np.clip(hint_rgb, 0, 1) * 255).astype(np.uint8))
                        .resize((tw, th), Image.LANCZOS), np.float32) / 255.0
        hm = np.asarray(hint_mask.resize((tw, th), Image.NEAREST), np.float32) / 255.0
        ch = (hr - 0.5) / 0.5
        ch = ch * hm[..., None]
        inp[0, 1:4] = ch.transpose(2, 0, 1)
        inp[0, 4] = hm
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    im = Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")
    return im.resize(gray.size, Image.LANCZOS), (tw, th)


def compose(gray, out_rgb):
    a = np.asarray(gray.convert("RGB"), np.float32) / 255.0
    y0 = (0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]) * 255.0
    b = np.asarray(out_rgb, np.float32) / 255.0
    cb = -0.168736 * b[..., 0] - 0.331264 * b[..., 1] + 0.5 * b[..., 2]
    cr = 0.5 * b[..., 0] - 0.418688 * b[..., 1] - 0.081312 * b[..., 2]
    r = y0 + 1.402 * cr * 255.0
    g = y0 - 0.344136 * cb * 255.0 - 0.714136 * cr * 255.0
    bl = y0 + 1.772 * cb * 255.0
    rgb = np.stack([r, g, bl], -1)
    return Image.fromarray(np.clip(rgb + 0.5, 0, 255).astype(np.uint8), "RGB")


def mean_ycc(im):
    a = np.asarray(im.convert("RGB"), np.float32) / 255.0
    cb = -0.168736 * a[..., 0] - 0.331264 * a[..., 1] + 0.5 * a[..., 2]
    cr = 0.5 * a[..., 0] - 0.418688 * a[..., 1] - 0.081312 * a[..., 2]
    ch = np.hypot(cb, cr)
    w = ch
    s = w.sum()
    if s <= 0:
        return 0.0, 0.0
    d = np.degrees(np.arctan2((cr * w).sum() / s, (cb * w).sum() / s)) % 360
    return d, float(ch.mean())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cbz", default="")
    ap.add_argument("--cap", type=int, default=512)
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    if not os.path.exists(MODEL):
        print("缺模型：%s" % MODEL)
        return 1
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

    def load(spec):
        if args.cbz:
            with zipfile.ZipFile(args.cbz) as z:
                return Image.open(io.BytesIO(z.read(spec))).convert("RGB")
        return Image.open(spec).convert("RGB")

    ref = load(args.color)
    page = load(args.page)
    gray = page.convert("L")
    W, H = page.size

    ref01 = np.asarray(ref.resize((W, H), Image.LANCZOS), np.float32) / 255.0
    mask_all = Image.new("L", (W, H), 255)

    # 低分辨率版本：把彩页压到 48x68 再放大 —— 只保留"大面积色块"，抹掉细节
    small = ref.resize((48, 48 * H // W), Image.LANCZOS).filter(ImageFilter.GaussianBlur(1.2))
    ref_low = np.asarray(small.resize((W, H), Image.BICUBIC), np.float32) / 255.0

    cases = [
        ("A 无提示（现状）", None, None),
        ("B 彩页整页提示", ref01, mask_all),
        ("C 彩页低清提示", ref_low, mask_all),
    ]

    # ---- 先跑无提示，用它自己的高彩区当"头发/衣服"的定位 ----
    base, _ = run(sess, gray, args.cap)
    ba = np.asarray(base, np.float32) / 255.0
    bcb = -0.168736 * ba[..., 0] - 0.331264 * ba[..., 1] + 0.5 * ba[..., 2]
    bcr = 0.5 * ba[..., 0] - 0.418688 * ba[..., 1] - 0.081312 * ba[..., 2]
    bch = np.hypot(bcb, bcr)

    # 彩页的"招牌色"：高彩像素的彩度加权均值（与 HueRef.refFrom 同口径）
    ra = np.asarray(ref, np.float32) / 255.0
    rcb = -0.168736 * ra[..., 0] - 0.331264 * ra[..., 1] + 0.5 * ra[..., 2]
    rcr = 0.5 * ra[..., 0] - 0.418688 * ra[..., 1] - 0.081312 * ra[..., 2]
    rch = np.hypot(rcb, rcr)
    hi = rch >= 0.13
    w = rch[hi]
    ref_rgb = np.stack([(ra[..., i][hi] * w).sum() / w.sum() for i in range(3)]).astype(np.float32)
    print("彩页招牌色 RGB = %s" % (ref_rgb * 255).round().astype(int))

    for thr in (0.13, 0.10):
        m = (bch >= thr).astype(np.uint8) * 255
        mk = Image.fromarray(m).filter(ImageFilter.MaxFilter(5))   # 膨胀 2px，给模型余量
        hint = np.zeros((H, W, 3), np.float32)
        hint[...] = ref_rgb
        cases.append(("D 高彩提示 ≥%.2f" % thr, hint, mk))

    tiles = []
    for name, hrgb, hmask in cases:
        col, size = run(sess, gray, args.cap, hrgb, hmask)
        comp = compose(gray, col)
        d, ch = mean_ycc(comp)
        print("%-16s 推理 %dx%d  合成后 平均色相 %.1f°  平均彩度 %.3f" % (name, size[0], size[1], d, ch))
        comp.save(os.path.join(OUT, "%s.png" % name.replace(" ", "_").replace("≥", "ge")))  # 每个策略单独存盘，别互相覆盖
        tiles.append((name, comp))

    dref, cref = mean_ycc(ref)
    print("%-16s              彩页 平均色相 %.1f°  平均彩度 %.3f" % ("REF 彩页", dref, cref))

    # 并排图
    tw = 300
    s = tw / float(W)
    th = int(H * s)
    W2 = tw * (len(tiles) + 1) + 8 * (len(tiles) + 2)
    canvas = Image.new("RGB", (W2, th + 30), "white")
    dr = ImageDraw.Draw(canvas)
    x = 8
    canvas.paste(ref.resize((tw, th), Image.LANCZOS), (x, 22))
    dr.text((x, 6), "REF 彩页", fill=(0, 0, 0))
    x += tw + 8
    for name, im in tiles:
        canvas.paste(im.resize((tw, th), Image.LANCZOS), (x, 22))
        dr.text((x, 6), name, fill=(0, 0, 0))
        x += tw + 8
    p = os.path.join(OUT, "compare.png")
    canvas.save(p)
    print("\n对比图：%s" % p)
    return 0


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    sys.exit(main())
