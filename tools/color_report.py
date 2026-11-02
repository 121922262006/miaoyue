# -*- coding: utf-8 -*-
"""整本上色结果体检：逐页统计彩度、色调偏移、纸面洁净度，挑出异常页。

为什么要这个：65 页一页页肉眼看不过来，而失败通常是成片的系统性偏差
（整页偏冷、整体过淡、纸面被染），用三个标量就能把可疑页排到前面。

三个指标（都在 YCbCr 上算）：
  · 彩度均值 mean_ch —— 有多少颜色（过低=发灰）
  · 色偏 hue_deg     —— 彩色区域的平均色相角（整本应集中在参考页附近，离群=某页串色）
  · 纸面残留 paper_ch—— 原页近白像素在输出里的彩度（>0.02 说明纸被染色）

用法：
  python tools/color_report.py --out 上色目录 --src book69.cbz
  python tools/color_report.py --out 上色目录 --src-pages 页目录
"""
import argparse
import io
import os
import re
import zipfile

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))


def ycc(rgb):
    a = rgb.astype(np.float64)
    y = 0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]
    cb = (-0.168736 * a[..., 0] - 0.331264 * a[..., 1] + 0.5 * a[..., 2]) / 255.0
    cr = (0.5 * a[..., 0] - 0.418688 * a[..., 1] - 0.081312 * a[..., 2]) / 255.0
    return y, cb, cr


def stats(out_rgb, src_rgb):
    y, cb, cr = ycc(out_rgb)
    ch = np.hypot(cb, cr)
    sy = ycc(src_rgb)[0]
    paper = sy >= 245
    colored = (y >= 40) & (y <= 250) & (ch >= 0.03)
    d = {
        'mean_ch': float(ch.mean()),
        'paper_ch': float(ch[paper].mean()) if paper.any() else 0.0,
        'colored_frac': float(colored.mean()),
    }
    if colored.sum() > 200:
        ang = np.degrees(np.arctan2(cr[colored], cb[colored]))
        d['hue_deg'] = float(np.degrees(np.arctan2(
            np.sin(np.radians(ang)).mean(), np.cos(np.radians(ang)).mean())) % 360)
        d['ch_p90'] = float(np.percentile(ch[colored], 90))
    else:
        d['hue_deg'] = float('nan')
        d['ch_p90'] = 0.0
    return d


def load_sources(book=None, pages_dir=None):
    """页号 → RGB。"""
    out = {}
    if book:
        z = zipfile.ZipFile(book)
        for n in sorted(z.namelist()):
            m = re.search(r'(\d+)\.(jpg|jpeg|png|webp)$', n, re.I)
            if not m:
                continue
            idx = int(m.group(1))
            out.setdefault(idx, np.asarray(
                Image.open(io.BytesIO(z.read(n))).convert('RGB'), np.uint8))
    if pages_dir:
        for f in sorted(os.listdir(pages_dir)):
            m = re.match(r'(\d+)\.(jpg|jpeg|png|webp)$', f, re.I)
            if m:
                out[int(m.group(1))] = np.asarray(
                    Image.open(os.path.join(pages_dir, f)).convert('RGB'), np.uint8)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', required=True, help='上色输出目录')
    ap.add_argument('--src', help='原始 CBZ')
    ap.add_argument('--src-pages', help='原始页目录')
    ap.add_argument('--top', type=int, default=8, help='列出多少个异常页')
    args = ap.parse_args()

    src = load_sources(os.path.abspath(args.src) if args.src else None,
                       os.path.abspath(args.src_pages) if args.src_pages else None)
    files = sorted(f for f in os.listdir(args.out) if f.endswith('.png'))
    rows = []
    for f in files:
        m = re.search(r'_p(\d+)\.png$', f)
        if not m:
            continue
        pno = int(m.group(1))
        # 输出可能是 "book69_p030.png"（页号来自书里），也可能是 "30_p000.png"（单页模式）
        cand = src.get(pno) if pno in src else None
        if cand is None and 0 in src:
            cand = src[0]
        if cand is None:
            continue
        out = np.asarray(Image.open(os.path.join(args.out, f)).convert('RGB'), np.uint8)
        if out.shape[:2] != cand.shape[:2]:
            out = np.asarray(Image.fromarray(out).resize(
                (cand.shape[1], cand.shape[0]), Image.BICUBIC), np.uint8)
        d = stats(out, cand)
        d['page'] = pno
        d['file'] = f
        rows.append(d)

    if not rows:
        print('没找到可分析的页（检查 --src/--src-pages 与文件名里的页号）')
        return 1

    ch = np.array([r['mean_ch'] for r in rows])
    pap = np.array([r['paper_ch'] for r in rows])
    hue = np.array([r['hue_deg'] for r in rows])
    print('页数 %d' % len(rows))
    print('  彩度均值  mean %.3f  中位 %.3f  最低 %.3f  最高 %.3f'
          % (ch.mean(), np.median(ch), ch.min(), ch.max()))
    print('  纸面残留  中位 %.4f  最差 %.4f' % (np.median(pap), pap.max()))
    good = ~np.isnan(hue)
    if good.sum():
        hv = hue[good]
        print('  色相角    中位 %.0f°  四分位 %.0f°~%.0f°'
              % (np.median(hv), np.percentile(hv, 25), np.percentile(hv, 75)))

    def show(title, idx):
        idx = [i for i in idx if i is not None]
        if not idx:
            return
        print('\n%s' % title)
        for i in idx[:args.top]:
            r = rows[i]
            print('  页%-3d 彩度 %.3f 纸面 %.4f 色相 %s  %s'
                  % (r['page'], r['mean_ch'], r['paper_ch'],
                     '%.0f°' % r['hue_deg'] if not np.isnan(r['hue_deg']) else '--', r['file']))

    order_ch = np.argsort(ch)
    show('最淡的几页（彩度低 → 可能没上上色或过于接近灰）', [int(i) for i in order_ch])
    show('最艳的几页', [int(i) for i in order_ch[::-1]])
    show('纸面残留最多的几页', [int(i) for i in np.argsort(pap)[::-1]])
    show('最饱和的几页（色度分高）', [int(i) for i in np.argsort([r['ch_p90'] for r in rows])[::-1]])
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
