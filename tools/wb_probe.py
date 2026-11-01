#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""探针 3：**全局白平衡**（只平移色度，不转色相）能不能把"米黄暖调"拉成"亮白冷调"。

## 为什么是这个方向

前两个探针证明了两件事：
1. 模型给整页用**一套色系**（第 20 页全是 113~144° 的暖橙），彩页是 327~344° 的冷蓝紫；
2. 皮肤(137.8°/0.101)、格裙(113.5°/0.100)、粉裙摆(127.5°/0.073)、头发(137.7°/0.158)
   **色相和彩度全都重合** → 任何"按色相改色"都必然要么漏裙摆、要么把脸涂蓝；
   色彩提示通道也一样（一给蓝，整张脸都蓝）。

但有一件事**可以安全做**：彩页的"纸"是**亮白偏冷**，本页的"纸"是**米黄偏暖**。
这是**低彩区的整体偏移**，平移它（等价于白平衡）不改变任何色相，皮肤只会"少一点黄"，
不会变蓝。视觉上整页会立刻从"发黄"变成"干净"。

## 做法

    paper(页) = 亮度高、彩度低的像素的彩度加权均值
    Δ = paper(彩页) − paper(本页)
    cb' = cb − Δcb · w,  cr' = cr − Δcr · w      （w 按彩度递减，保住高彩区不被洗白）

用法:
  python tools/wb_probe.py --cbz book.cbz --color 01.webp --page 20.webp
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
OUT = os.path.join(HERE, "wb_probe_out")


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


def paper_vec(rgb01):
    """纸：亮度高、彩度低的那批像素的彩度加权均值。"""
    y, cb, cr, ch = ycc(rgb01)
    m = (y >= 200) & (ch <= 0.06)
    if m.sum() < 100:
        return 0.0, 0.0, 0.0, int(m.sum())
    w = np.maximum(1e-6, ch[m])
    s = w.sum()
    return float((cb[m] * w).sum() / s), float((cr[m] * w).sum() / s), float(ch[m].mean()), int(m.sum())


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
    # 合成：亮度取原图
    y0, _, _, _ = ycc(np.asarray(gray.convert("RGB"), np.float32) / 255.0)
    _, cb, cr, _ = ycc(np.asarray(out, np.float32) / 255.0)

    rcb, rcr, rch, rn = paper_vec(np.asarray(ref, np.float32) / 255.0)
    pcb, pcr, pch, pn = paper_vec(np.asarray(out, np.float32) / 255.0)
    print("彩页纸  cb=%.4f cr=%.4f (n=%d)" % (rcb, rcr, rn))
    print("本页纸  cb=%.4f cr=%.4f (n=%d)" % (pcb, pcr, pn))
    dcb, dcr = rcb - pcb, rcr - pcr
    print("Δ      cb=%.4f cr=%.4f  |Δ|=%.4f" % (dcb, dcr, np.hypot(dcb, dcr)))

    tiles = []
    base = Image.fromarray(to_rgb(y0, cb, cr), "RGB")
    tiles.append(("A 无处理", base))
    base.save(os.path.join(OUT, "A.png"))

    ch = np.hypot(cb, cr)
    for k, name in ((1.0, "B 全量白平衡"), (0.7, "C 70% 白平衡")):
        # w：高彩区保得更多（那里是发色/衣服，不该被洗白）；低彩区（纸）全额平移
        w = np.clip(1.0 - ch / 0.18, 0.0, 1.0)
        ncb = cb - dcb * w * k
        ncr = cr - dcr * w * k
        im = Image.fromarray(to_rgb(y0, ncb, ncr), "RGB")
        tiles.append((name, im))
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
