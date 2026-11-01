#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用**第一页彩页**当调色板，去校准后面黑白页的上色结果。

## 用户的原话

> 很多漫画都是这样第一页是彩页，其他页是黑白页，黑白页上色可以参考第一页的彩页

这个思路比现在 App 里的做法强得多。现状 `ColorizeBackend.paletteSnap` 是
**拿上色后的黑白页自己建板**（`PaletteStore.extractFrom(listOf(bmp))`）——
那是模型猜出来的颜色，拿它当基准等于"以错为准"。彩页是**作者画的真彩**，
才是可信的基准。

## 两个必须一起看的问题

1. **能不能真的更接近彩页**：指标用色相直方图交集（12 桶，按彩度加权）。
   分母口径：把彩页本身和吸附后的黑白页都按同一套桶统计。
2. **会不会把黑白页染脏**：`纸环`（外圈 5% 亮平像素彩度）+ `亮平区`。
   硬套调色板最典型的翻车就是"整页泛蓝/泛黄"。

## 为什么不能无脑 snap

正文里往往有**封面没画过的角色**（这本 69 页的第 20 页就有两个人物，
封面只画了一个）。逐像素吸到"最近的调色板色"会把第二角色的发色
硬拉成第一角色的蓝发。所以加两道门：

    min_chroma  彩度低于它不动（白气泡/黑线/灰网点）
    max_dist    离最近的调色板色**太远**就不动（那是调色板里没有的颜色）

只"够彩 + 够近"的像素才被拉。这是"参考"，不是"硬套"。

## 用法

    python tools/palette_ref.py --dir tools/real_book/pages \
        --ref 01 --pages 05,20,31,47 --sheet tools/palette_ref
"""
import argparse
import glob
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import paper_cc as PC  # noqa: E402
import paper_eval as P  # noqa: E402


# ----------------------------------------------------------------------
#  调色板：numpy k-means++（与 App 的 Palette.cluster 同思路，够验证用）
# ----------------------------------------------------------------------

def kmeans(pixels, k, iters=20, seed=20261019):
    """pixels: (N,3) float32 0..255。返回 [(r,g,b)] 按簇大小降序。"""
    n = len(pixels)
    if n == 0:
        return []
    rng = np.random.RandomState(seed)
    k = min(k, n)
    # k-means++ 初始化
    centers = [pixels[rng.randint(n)]]
    d2 = ((pixels - centers[0]) ** 2).sum(1)
    for _ in range(k - 1):
        s = d2.sum()
        if s <= 0:
            break
        idx = int(np.searchsorted(np.cumsum(d2), rng.rand() * s))
        idx = min(idx, n - 1)
        centers.append(pixels[idx])
        d2 = np.minimum(d2, ((pixels - pixels[idx]) ** 2).sum(1))
    cen = np.array(centers, np.float32)
    m = len(cen)
    for _ in range(iters):
        d = ((pixels[:, None, :] - cen[None, :, :]) ** 2).sum(2)
        a = d.argmin(1)
        moved = 0.0
        for j in range(m):
            sel = pixels[a == j]
            if len(sel):
                nc = sel.mean(0)
                moved = max(moved, float(np.abs(nc - cen[j]).max()))
                cen[j] = nc
        if moved < 0.5:
            break
    d = ((pixels[:, None, :] - cen[None, :, :]) ** 2).sum(2)
    a = d.argmin(1)
    cnt = np.bincount(a, minlength=m)
    order = np.argsort(-cnt)
    out = []
    for j in order:
        if cnt[j] > 0:
            out.append(tuple(int(v + 0.5) for v in cen[j]))
    return out


def palette_of(im, k=10, long_edge=256, max_samples=20000, seed=20261019):
    """从一张（或几张）图里采样聚色。返回 [(r,g,b)] 按权重降序。"""
    ims = im if isinstance(im, (list, tuple)) else [im]
    px = []
    per = max(1, max_samples // len(ims))
    for x in ims:
        t = x.copy()
        t.thumbnail((long_edge, long_edge), Image.LANCZOS)
        a = np.asarray(t.convert("RGB"), np.uint8).reshape(-1, 3).astype(np.float32)
        if len(a) > per:
            a = a[np.random.RandomState(seed).choice(len(a), per, replace=False)]
        px.append(a)
    return kmeans(np.concatenate(px), k, seed=seed)


# ----------------------------------------------------------------------
#  吸附（带两道门）
# ----------------------------------------------------------------------

def snap(rgb, pal, strength=0.35, min_chroma=24, max_dist=90.0):
    """把"够彩且够近"的像素往调色板拉。

    strength   0=不动 1=完全替换
    min_chroma 彩度（max-min，255 刻度）低于它不动
    max_dist   redmean 距离超过它不动（调色板里没有的颜色，别硬套）
    """
    a = np.asarray(rgb, np.float32)
    h, w = a.shape[:2]
    out = a.copy()
    ch = a.max(2) - a.min(2)
    mask = ch >= min_chroma
    if not mask.any() or not pal:
        return rgb
    pal_a = np.array(pal, np.float32)
    px = a[mask]                                   # (M,3)
    # redmean 距离（与 App 的 Palette.redmean2 同口径，只是没开方）
    dr = px[:, None, 0] - pal_a[None, :, 0]
    dg = px[:, None, 1] - pal_a[None, :, 1]
    db = px[:, None, 2] - pal_a[None, :, 2]
    rbar = (px[:, None, 0] + pal_a[None, :, 0]) / 2.0
    d2 = (2 + rbar / 256) * dr * dr + 4 * dg * dg + (2 + (255 - rbar) / 256) * db * db
    j = d2.argmin(1)
    near = pal_a[j]
    dist = np.sqrt(d2[np.arange(len(j)), j])
    keep = dist <= max_dist
    blend = (px + (near - px) * strength)
    blended = np.where(keep[:, None], blend, px)
    out[mask] = blended
    return Image.fromarray(np.clip(out, 0, 255).astype(np.uint8), "RGB")


# ----------------------------------------------------------------------
#  指标
# ----------------------------------------------------------------------

def hue_hist(rgb, bins=12):
    """按彩度加权的色相直方图（归一化到 sum=1）。"""
    a = np.asarray(rgb, np.float32) / 255.0
    _, cb, cr = C.ycc(a)
    ch = np.hypot(cb, cr)
    hue = (np.degrees(np.arctan2(cr, cb)) + 360) % 360
    idx = (hue / (360.0 / bins)).astype(np.int32) % bins
    h = np.bincount(idx.ravel(), weights=ch.ravel(), minlength=bins)
    s = h.sum()
    return h / s if s > 0 else h


def inter(a, b):
    return float(np.minimum(a, b).sum())


def bright_chroma(rgb, gray, thr=235):
    a = np.asarray(rgb, np.float32) / 255.0
    _, cb, cr = C.ycc(a)
    c = np.hypot(cb, cr)
    m = gray > thr / 255.0
    return float(c[m].mean()) if m.any() else float("nan")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--ref", default="01", help="彩页（建板用）的页名子串，逗号分隔可多张")
    ap.add_argument("--pages", default="", help="要校准的黑白页，逗号分隔；空=全部非彩页")
    ap.add_argument("--k", type=int, default=10)
    ap.add_argument("--strength", type=float, default=0.35)
    ap.add_argument("--min-chroma", type=float, default=24)
    ap.add_argument("--max-dist", type=float, default=90.0)
    ap.add_argument("--cache", default="")
    ap.add_argument("--sheet", default="")
    ap.add_argument("--cap", type=int, default=512)
    args = ap.parse_args()

    files = sorted(glob.glob(os.path.join(args.dir, "*")))
    files = [f for f in files if f.lower().endswith((".png", ".jpg", ".jpeg", ".webp"))]

    refs = [f for f in files if any(k in os.path.basename(f) for k in args.ref.split(","))]
    if not refs:
        raise SystemExit("找不到彩页: %s" % args.ref)
    print("彩页 %d 张：%s" % (len(refs), [os.path.basename(r) for r in refs]))

    ref_ims = [Image.open(f).convert("RGB") for f in refs]
    pal = palette_of(ref_ims, args.k)
    print("调色板 %d 色：" % len(pal), pal)

    if args.pages:
        keys = [s.strip() for s in args.pages.split(",") if s.strip()]
        todo = [f for f in files if any(k in os.path.basename(f) for k in keys)]
    else:
        todo = [f for f in files if f not in refs]
    print("待校准 %d 页" % len(todo))

    import onnxruntime as ort
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
    data = P.infer_all(sess, todo, args.cap, args.cache or None)

    # 彩页直方图（真值参照）
    ref_hist = hue_hist(ref_ims[0])

    rows = []
    for d in data:
        p = PC.prepare(d, 246 / 255.0)
        rgb, _ = PC.compose(p, "base", gray=d["gray"])
        base = Image.fromarray(rgb, "RGB")
        snapped = snap(base, pal, args.strength, args.min_chroma, args.max_dist)
        rows.append(dict(
            name=d["name"], base=base, snap=snapped, gray=d["gray"],
            src=Image.open(os.path.join(args.dir, d["name"])).convert("RGB"),
            h_base=hue_hist(base), h_snap=hue_hist(snapped),
            ring_base=P.paper_ring(base, d["gray"]),
            ring_snap=P.paper_ring(snapped, d["gray"]),
            br_base=bright_chroma(base, d["gray"]),
            br_snap=bright_chroma(snapped, d["gray"]),
        ))

    print()
    print("%-14s %16s %16s %14s" % ("页", "与彩页交集 前→后", "纸环 前→后", "亮平区 前→后"))
    for r in rows:
        print("%-14s %7.3f→%7.3f %7.4f→%7.4f %7.4f→%7.4f" % (
            r["name"][:14], inter(ref_hist, r["h_base"]), inter(ref_hist, r["h_snap"]),
            r["ring_base"], r["ring_snap"], r["br_base"], r["br_snap"]))

    def av(k):
        v = [r[k] for r in rows if not np.isnan(r[k])]
        return sum(v) / len(v) if v else float("nan")
    n = len(rows)
    print("%-14s %7.3f→%7.3f %7.4f→%7.4f %7.4f→%7.4f" % (
        "均值",
        sum(inter(ref_hist, r["h_base"]) for r in rows) / n,
        sum(inter(ref_hist, r["h_snap"]) for r in rows) / n,
        av("ring_base"), av("ring_snap"), av("br_base"), av("br_snap")))
    print("（与彩页交集要**升**=更像彩页；纸环/亮平区要**不动**=没染脏）")

    if args.sheet:
        cell = 300
        tiles = []
        for r in rows:
            for im in (r["src"], r["base"], r["snap"]):
                t = im.copy()
                t.thumbnail((cell, cell), Image.LANCZOS)
                tiles.append(t)
        cols = 3
        cw = max(t.width for t in tiles)
        ch = max(t.height for t in tiles)
        sheet = Image.new("RGB", (cw * cols, ch * len(rows)), "white")
        for i, t in enumerate(tiles):
            sheet.paste(t, ((i % cols) * cw, (i // cols) * ch))
        sheet.save(args.sheet + ".png")
        print("对比图 %s.png（每行：原图 / 现状 / 彩页校准）" % args.sheet)


if __name__ == "__main__":
    main()
