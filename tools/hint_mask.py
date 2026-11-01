#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""两趟「掩码提示」：只给头发/衣服上提示，看皮肤能不能活下来。

## 为什么这个还没被否定

`hint_probe.py` 的 D 档做过"高彩区提示"，数字对了（331.5° vs 彩页 330.9°），
但当时只看了**缩略总览**，没有把脸单独裁出来看 —— 而脸才是唯一的判据
（前几轮的教训：数字对了、画面废了）。

`hint_alpha.py` 证明提示强度没有中间态（α=0 暖、α≥0.6 全蓝、α=0.2~0.4 直接褪成灰）。
那是**整页提示**的结论。掩码提示是另一回事：
  - 掩码 = 第 1 趟（无提示）里彩度 ≥ 0.13 的像素，形态学膨胀后**只覆盖发/衣**；
  - 提示色 = 彩页基准色。

如果模型是"局部条件"，发/衣会变蓝而脸不动 → 这条路成立；
如果模型把它当"整页条件"，脸会跟着蓝 → 和整页提示没区别，彻底死路。

## 输出

  <out>/p1.png        第 1 趟（无提示）合成图
  <out>/p2.png        第 2 趟（掩码提示）合成图
  <out>/mask.png      掩码本身（白=提示）
  <out>/face_p1.png / face_p2.png   同一处脸部 3 倍放大
  <out>/cmp.png       彩页 | p1 | p2 三联

用法:
  python tools/hint_mask.py --color color01.png --page raw20.png
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from color_gap import compose_keep_luma, ycc  # noqa: E402
from hint_alpha import ref_rgb01, round32  # noqa: E402


def infer(sess, gray, cap, hint_rgb=None, mask=None):
    w, h = gray.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = round32(w * s), round32(h * s)
    g = np.asarray(gray.resize((tw, th), Image.LANCZOS), np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g
    if hint_rgb is not None and mask is not None:
        c = (np.array(hint_rgb, np.float32) - 0.5) / 0.5
        inp[0, 1:4] = c[:, None, None]
        m = np.asarray(mask.resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        inp[0, 4] = m
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    im = Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")
    return im.resize(gray.size, Image.LANCZOS), (tw, th)


def chroma_mask(img, lo=0.13, grow=5):
    """彩度 ≥ lo 的像素 → 膨胀 grow 像素。只用来圈发/衣。"""
    a = np.asarray(img, np.float32) / 255.0
    y, _, _, ch = ycc(a)
    m = (ch >= lo) & (y >= 40) & (y <= 250)
    im = Image.fromarray((m * 255).astype(np.uint8), "L")
    if grow > 0:
        im = im.filter(ImageFilter.MaxFilter(grow * 2 + 1))
    return im


def face_box(size):
    w, h = size
    # 第 20 页：右侧戴帽子那位，头在画面中上部偏右
    return (int(w * 0.33), int(h * 0.05), int(w * 0.62), int(h * 0.32))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--out", default=os.path.join(HERE, "colorize_out", "hint_mask"))
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(
        os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx"),
        providers=["CPUExecutionProvider"],
    )
    gray = Image.open(args.page).convert("L")
    ref = Image.open(args.color).convert("RGB")
    hint = ref_rgb01(ref)

    p1raw, _ = infer(sess, gray, args.cap)
    p1 = compose_keep_luma(gray, p1raw)
    mask = chroma_mask(p1raw, 0.13, 5)
    p2raw, _ = infer(sess, gray, args.cap, hint, mask)
    p2 = compose_keep_luma(gray, p2raw)

    os.makedirs(args.out, exist_ok=True)
    p1.save(os.path.join(args.out, "p1.png"))
    p2.save(os.path.join(args.out, "p2.png"))
    mask.save(os.path.join(args.out, "mask.png"))

    box = face_box(p1.size)
    for tag, im in (("p1", p1), ("p2", p2)):
        c = im.crop(box)
        c.resize((c.width * 3, c.height * 3), Image.LANCZOS).save(
            os.path.join(args.out, "face_%s.png" % tag))

    # 三联：彩页（缩到同高） | p1 | p2
    th = 900
    def fit(im):
        return im.resize((int(im.width * th / im.height), th), Image.LANCZOS)
    parts = [fit(ref), fit(p1), fit(p2)]
    W = sum(p.width for p in parts)
    cmp_ = Image.new("RGB", (W, th), (255, 255, 255))
    x = 0
    for p in parts:
        cmp_.paste(p, (x, 0))
        x += p.width
    cmp_.save(os.path.join(args.out, "cmp.png"))
    print("已写", args.out)


if __name__ == "__main__":
    main()
