#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""真实书库（C:\\迅雷云盘\\本子.zip）的盘点：每本书的页数、尺寸、彩度。

为什么先盘点而不是直接跑：
  1. 这是 27 GB / 3.7 万页的真实语料，全跑一遍 PC 侧要 40+ 小时，
     必须先知道"哪几本值得跑"，否则时间全花在重复的同类页上。
  2. 库里混着**全彩本**（原画画集）和**黑白本**（线稿），
     而 App 的彩度闸就是为这个设计的 —— 盘点能顺带验证闸的分档对不对。

口径（与 App 对齐）：
  - `chromaOf`：白点归一后的平均彩度，见 ColorizeBackend.chromaOf
    （取最亮 3% 像素当"纸的白"，再算 |Cb,Cr| 均值）—— 这里用简化版：
    先按 99.7 分位白点归一，再算平均彩度。分档阈值仍用 GATE_MONO=3 / GATE_COLOR=8。
  - 页序：按文件名自然排序（App 用 NaturalOrder）。

用法：
  python tools/bench_real_books.py                 # 全库盘点（约 5~8 分钟）
  python tools/bench_real_books.py --limit 40      # 只盘前 40 本（快）
  python tools/bench_real_books.py --pick           # 打印候选清单
"""
import argparse
import collections
import io
import json
import os
import re
import sys
import time
import zipfile

import numpy as np
from PIL import Image

ZIP = r"C:\迅雷云盘\本子.zip"
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "bench_books.json")

IMG_EXT = (".jpg", ".jpeg", ".png", ".webp", ".bmp")


def natural_key(s):
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", s)]


def chroma_of(im):
    """白点归一后的平均彩度（0..255 刻度上的 |Cb,Cr|）。"""
    a = np.asarray(im.convert("RGB"), np.float32)
    # 白点：取最亮的 0.3% 像素，用它们的均值当"纸的白"
    lum = a @ np.array([0.299, 0.587, 0.114], np.float32)
    thr = np.percentile(lum, 99.7)
    white = a[lum >= thr].mean(axis=0)
    white = np.maximum(white, 1.0)
    a = np.clip(a * (255.0 / white), 0, 255)
    r, g, b = a[..., 0], a[..., 1], a[..., 2]
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b + 128
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b + 128
    return float(np.hypot(cb - 128, cr - 128).mean())


def gate_of(c):
    if c < 3.0:
        return "MONO"
    if c < 8.0:
        return "UNSURE"
    return "COLORED"


def survey(z, limit=None):
    names = [x for x in z.namelist() if not x.endswith("/")]
    books = collections.defaultdict(list)
    for x in names:
        p = x.split("/")
        if len(p) >= 4:
            books["/".join(p[1:3])].append(x)
        elif len(p) == 3:
            books["/".join(p[1:2])].append(x)
    keys = sorted(books, key=natural_key)
    if limit:
        keys = keys[:limit]

    rows = []
    t0 = time.time()
    for i, k in enumerate(keys):
        pages = sorted(books[k], key=natural_key)
        pages = [p for p in pages if p.lower().endswith(IMG_EXT)]
        if not pages:
            continue
        info = z.getinfo(pages[0])
        picks = [pages[0], pages[len(pages) // 2], pages[-1]]
        cs, sizes = [], []
        for p in picks:
            try:
                im = Image.open(io.BytesIO(z.read(p)))
                sizes.append(im.size)
                im.thumbnail((256, 256))
                cs.append(chroma_of(im))
            except Exception:
                pass
        if not cs:
            continue
        c = float(np.mean(cs))
        rows.append(dict(
            book=k, pages=len(pages),
            bytes=sum(z.getinfo(p).file_size for p in pages),
            w=sizes[0][0], h=sizes[0][1],
            chroma=round(c, 2), gate=gate_of(c),
            chroma_pages=[round(x, 2) for x in cs],
        ))
        print("%3d/%d  %-34s %5d 页  %5dx%-5d  C=%5.2f  %-7s  %5.1fs" % (
            i + 1, len(keys), k[:34], len(pages), sizes[0][0], sizes[0][1],
            c, gate_of(c), time.time() - t0), flush=True)
    return rows


def summarize(rows):
    print()
    print("=" * 100)
    tot_pages = sum(r["pages"] for r in rows)
    tot_gb = sum(r["bytes"] for r in rows) / (1 << 30)
    print("书 %d 本 / %d 页 / %.1f GB" % (len(rows), tot_pages, tot_gb))
    cnt = collections.Counter(r["gate"] for r in rows)
    pg = collections.Counter()
    for r in rows:
        pg[r["gate"]] += r["pages"]
    print("%-8s %6s %8s %8s" % ("分档", "本数", "页数", "占比"))
    for g in ("MONO", "UNSURE", "COLORED"):
        print("%-8s %6d %8d %7.1f%%" % (g, cnt[g], pg[g], 100.0 * pg[g] / max(1, tot_pages)))
    print()
    res = collections.Counter("%dx%d" % (r["w"], r["h"]) for r in rows)
    print("尺寸分布（前 8）:", res.most_common(8))
    pcs = sorted(r["pages"] for r in rows)
    print("页数分布: 中位 %d / 均值 %.0f / 最大 %d / 最小 %d" % (
        pcs[len(pcs) // 2], sum(pcs) / len(pcs), pcs[-1], pcs[0]))
    print()
    print("彩度最高的 10 本（最可能是原画画集）:")
    for r in sorted(rows, key=lambda x: -x["chroma"])[:10]:
        print("   C=%5.2f %5d 页  %s" % (r["chroma"], r["pages"], r["book"][:50]))
    print("彩度最低的 10 本（最可能是纯黑白线稿）:")
    for r in sorted(rows, key=lambda x: x["chroma"])[:10]:
        print("   C=%5.2f %5d 页  %s" % (r["chroma"], r["pages"], r["book"][:50]))
    print("彩度落在模糊区 3~8 的（闸最难判的）:")
    for r in sorted([x for x in rows if 3 <= x["chroma"] < 8], key=lambda x: x["chroma"])[:12]:
        print("   C=%5.2f %5d 页  %s" % (r["chroma"], r["pages"], r["book"][:50]))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=None)
    ap.add_argument("--zip", default=ZIP)
    ap.add_argument("--pick", action="store_true", help="只打印候选清单，不重新盘点")
    args = ap.parse_args()

    if args.pick:
        rows = json.load(open(OUT, encoding="utf-8"))
    else:
        z = zipfile.ZipFile(args.zip)
        rows = survey(z, args.limit)
        json.dump(rows, open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        summarize(rows)
    print()
    print("已写 %s" % OUT)


if __name__ == "__main__":
    main()
