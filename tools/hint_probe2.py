#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""探针 2：双提示（头发=彩页蓝 / 皮肤=彩页肤色），看能不能同时"蓝发 + 正常肤色"。

## 为什么需要"找皮肤"

`hint_probe.py` 的结论：这个模型的色彩提示是**整页全局条件** —— 只提示头发，
它也会把整张脸往蓝里画（实测 D 档：脸变蓝灰）。
所以必须**同时把皮肤也提示成肤色**，否则无解。

而模型输出里皮肤和衣服的色相/彩度是重合的（脸 137.8°/0.101、格裙 113.5°/0.100），
**颜色上分不开**。只能用空间特征：
  - 皮肤是**大块、平滑**（没有网点、没有排线、没有格纹）
  - 亮度偏高
  - 彩度中等

本脚本把这三条组合成掩码，先**把掩码画出来给人看**（掩码对不对比结果好不好更重要），
再跑双提示。

用法:
  python tools/hint_probe2.py --cbz book.cbz --color 01.webp --page 20.webp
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
OUT = os.path.join(HERE, "hint_probe2_out")


def round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def run(sess, gray, cap, hints=()):
    """hints: [(rgb01 HxWx3, mask L)]，多组提示叠加。"""
    w, h = gray.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = round32(w * s), round32(h * s)
    g = np.asarray(gray.resize((tw, th), Image.LANCZOS), np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g
    if hints:
        ch_acc = np.zeros((th, tw, 3), np.float32)
        mk_acc = np.zeros((th, tw), np.float32)
        for hrgb, hmask in hints:
            hr = np.asarray(Image.fromarray((np.clip(hrgb, 0, 1) * 255).astype(np.uint8))
                            .resize((tw, th), Image.LANCZOS), np.float32) / 255.0
            hm = np.asarray(hmask.resize((tw, th), Image.NEAREST), np.float32) / 255.0
            sel = hm > 0
            ch_acc[sel] = ((hr[sel] - 0.5) / 0.5)
            mk_acc[sel] = 1.0
        inp[0, 1:4] = ch_acc.transpose(2, 0, 1)
        inp[0, 4] = mk_acc
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    im = Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")
    return im.resize(gray.size, Image.LANCZOS), (tw, th)


def ycc(rgb01):
    r, g, b = rgb01[..., 0], rgb01[..., 1], rgb01[..., 2]
    y = (0.299 * r + 0.587 * g + 0.114 * b) * 255.0
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return y, cb, cr, np.hypot(cb, cr)


def compose(gray, out_rgb):
    a = np.asarray(gray.convert("RGB"), np.float32) / 255.0
    y0, _, _, _ = ycc(a)
    _, cb, cr, _ = ycc(np.asarray(out_rgb, np.float32) / 255.0)
    r = y0 + 1.402 * cr * 255.0
    g = y0 - 0.344136 * cb * 255.0 - 0.714136 * cr * 255.0
    b = y0 + 1.772 * cb * 255.0
    return Image.fromarray(np.clip(np.stack([r, g, b], -1) + 0.5, 0, 255).astype(np.uint8), "RGB")


def local_std(a, r=2):
    """5x5 局部标准差（积分图，不依赖 scipy）。

    注意：积分图要多留一行一列的 0，否则窗口会错位一个像素
    （第一次写成了 `cc[k:, k:]`，结果得到 (H-1, W-1)，和图像对不上）。
    """
    k = 2 * r + 1
    p = np.pad(a, r, mode="edge")
    h, w = p.shape
    P = np.zeros((h + 1, w + 1), np.float64)
    P2 = np.zeros((h + 1, w + 1), np.float64)
    P[1:, 1:] = p.cumsum(0).cumsum(1)
    P2[1:, 1:] = (p * p).cumsum(0).cumsum(1)

    def box(cc):
        return cc[k:, k:] - cc[:-k, k:] - cc[k:, :-k] + cc[:-k, :-k]

    n = k * k
    mean = box(P) / n
    var = np.maximum(box(P2) / n - mean * mean, 0)
    return np.sqrt(var)


def skin_mask(y, ch, std, lo_y=140, hi_y=240, lo_c=0.05, hi_c=0.14, max_std=7.0):
    m = (y >= lo_y) & (y <= hi_y) & (ch >= lo_c) & (ch <= hi_c) & (std <= max_std)
    im = Image.fromarray((m.astype(np.uint8) * 255))
    im = im.filter(ImageFilter.MedianFilter(5)).filter(ImageFilter.MinFilter(3)).filter(ImageFilter.MaxFilter(5))
    return np.asarray(im) > 127


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cbz", default="")
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--skin-box", default="", help="彩页肤色的取样框 x0,y0,x1,y1")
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
    W, H = page.size

    # ① 无提示 → 模型自己的语义
    base, _ = run(sess, gray, args.cap)
    b = np.asarray(base, np.float32) / 255.0
    by, bcb, bcr, bch = ycc(b)

    # ② 彩页的招牌色（高彩）与肤色（取样框）
    r = np.asarray(ref, np.float32) / 255.0
    ry, rcb, rcr, rch = ycc(r)
    hi = rch >= 0.13
    w = rch[hi]
    ref_hi = np.stack([(r[..., i][hi] * w).sum() / w.sum() for i in range(3)]).astype(np.float32)
    if args.skin_box:
        x0, y0, x1, y1 = [int(v) for v in args.skin_box.split(",")]
        sub = r[y0:y1, x0:x1]
        sy, scb, scr, sch = ycc(sub)
        sel = (sy > 60) & (sy < 250) & (sch > 0.02)
        ww = sch[sel]
        ref_skin = np.stack([(sub[..., i][sel] * ww).sum() / ww.sum() for i in range(3)]).astype(np.float32)
    else:
        ref_skin = ref_hi
    print("彩页招牌色 %s   彩页肤色 %s"
          % ((ref_hi * 255).round().astype(int), (ref_skin * 255).round().astype(int)))

    # ③ 掩码
    hair = bch >= 0.13
    std = local_std(by)
    skin = skin_mask(by, bch, std) & ~hair
    print("头发掩码 %d px   皮肤掩码 %d px" % (hair.sum(), skin.sum()))

    vis = np.asarray(page.convert("RGB")).copy()
    vis[hair] = (vis[hair] * 0.3 + np.array([0, 90, 255]) * 0.7).astype(np.uint8)
    vis[skin] = (vis[skin] * 0.3 + np.array([255, 140, 60]) * 0.7).astype(np.uint8)
    Image.fromarray(vis).save(os.path.join(OUT, "mask.png"))

    # ④ 双提示
    hh = np.zeros((H, W, 3), np.float32); hh[...] = ref_hi
    hs = np.zeros((H, W, 3), np.float32); hs[...] = ref_skin
    mh = Image.fromarray((hair.astype(np.uint8) * 255)).filter(ImageFilter.MaxFilter(5))
    ms = Image.fromarray((skin.astype(np.uint8) * 255)).filter(ImageFilter.MaxFilter(3))

    cases = [
        ("A 无提示", ()),
        ("E 双提示(发蓝+肤肤色)", ((hh, mh), (hs, ms))),
        ("F 只提示发", ((hh, mh),)),
    ]
    tiles = []
    for name, hints in cases:
        col, size = run(sess, gray, args.cap, hints)
        comp = compose(gray, col)
        cy, ccb, ccr, cch = ycc(np.asarray(comp, np.float32) / 255.0)
        ok = (cy >= 40) & (cy <= 250)
        ww = cch[ok]
        d = np.degrees(np.arctan2((ccr[ok] * ww).sum() / ww.sum(), (ccb[ok] * ww).sum() / ww.sum())) % 360
        print("%-22s 平均色相 %.1f° 平均彩度 %.3f" % (name, d, ww.mean()))
        comp.save(os.path.join(OUT, "%s.png" % name.split()[0]))
        tiles.append((name, comp))

    ry2 = np.asarray(ref, np.float32) / 255.0
    rY, rcb2, rcr2, rch2 = ycc(ry2)
    ok = (rY >= 40) & (rY <= 250)
    ww = rch2[ok]
    d = np.degrees(np.arctan2((rcr2[ok] * ww).sum() / ww.sum(), (rcb2[ok] * ww).sum() / ww.sum())) % 360
    print("%-22s 平均色相 %.1f° 平均彩度 %.3f" % ("REF 彩页", d, ww.mean()))

    tw = 300
    s = tw / float(W)
    th = int(H * s)
    cv = Image.new("RGB", (tw * (len(tiles) + 1) + 8 * (len(tiles) + 2), th + 30), "white")
    dr = ImageDraw.Draw(cv)
    x = 8
    cv.paste(ref.resize((tw, th), Image.LANCZOS), (x, 22)); dr.text((x, 6), "REF", fill=(0, 0, 0))
    x += tw + 8
    for name, im in tiles:
        cv.paste(im.resize((tw, th), Image.LANCZOS), (x, 22)); dr.text((x, 6), name, fill=(0, 0, 0))
        x += tw + 8
    cv.save(os.path.join(OUT, "compare.png"))
    print("\n掩码：%s\n对比：%s" % (os.path.join(OUT, "mask.png"), os.path.join(OUT, "compare.png")))
    return 0


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    sys.exit(main())
