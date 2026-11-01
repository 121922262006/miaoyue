#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把「纯数字线稿」变成「像扫描件的线稿」—— 只为做对照实验，不改内容。

## 为什么需要这一步（实测出来的，不是假设）

Qwen-Image 造的线稿，皮肤/衣服的填充是**纯白 255**。而 App 的**纸白保护**
是 `k = 1 - smoothstep(0.95, 1.0, Y)`，Y>242 就往下削。实测一页：

    模型输出平均彩度 6.67 → 导向滤波后 6.18 → **纸白保护后 1.29**
    （这一页 89.4% 的像素 Y>237）

结果就是**上色后与原图肉眼无差别**。这不是模型不行，是"纯白填充"与"纸白"
在数值上完全重合，纸白保护分不开"该上色的白衬衫"和"不该染色的纸"。

真实扫描件不是这样：纸基通常在 240~252 且带噪声与压缩纹理，
皮肤/衣服的白会被压到 225~245 —— 这段差就是纸白保护能工作的空间。

所以本脚本把白点从 255 压到 ~246 并加噪声，模拟一次真实扫描。
**只做这一件事**（灰度化 + 白点下压 + 噪声 + JPEG），不改线条、不改构图。

## 用法

    python tools/scanify.py tools/test_book tools/test_book_scan
    python tools/scanify.py tools/test_book tools/test_book_scan --paper 244 --noise 2.0
"""
import argparse
import os

import numpy as np
from PIL import Image


def scanify(im, paper=246, noise=1.8, seed=0):
    """白点 255 → paper，加零均值噪声，返回 RGB。"""
    g = np.asarray(im.convert("L"), np.float32)
    # 线性压缩：0 保持 0，255 映射到 paper
    g = g * (paper / 255.0)
    rnd = np.random.RandomState(seed)
    g = g + rnd.normal(0, noise, g.shape).astype(np.float32)
    g = np.clip(g, 0, 255).astype(np.uint8)
    return Image.fromarray(g, "L").convert("RGB")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("dst")
    ap.add_argument("--paper", type=float, default=246)
    ap.add_argument("--noise", type=float, default=1.8)
    ap.add_argument("--quality", type=int, default=92)
    args = ap.parse_args()

    os.makedirs(args.dst, exist_ok=True)
    names = sorted(n for n in os.listdir(args.src)
                   if n.lower().endswith((".png", ".jpg", ".jpeg", ".webp")))
    for i, n in enumerate(names):
        im = Image.open(os.path.join(args.src, n))
        out = scanify(im, args.paper, args.noise, seed=1000 + i)
        op = os.path.join(args.dst, os.path.splitext(n)[0] + ".jpg")
        out.save(op, quality=args.quality, subsampling=1)
        if (i + 1) % 10 == 0 or i + 1 == len(names):
            print("  %d/%d" % (i + 1, len(names)), flush=True)
    print("完成：%d 页 → %s（白点 %.0f，噪声 σ=%.1f）" % (
        len(names), args.dst, args.paper, args.noise))


if __name__ == "__main__":
    main()
