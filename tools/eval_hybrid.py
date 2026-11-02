#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""上色「双模型串联」评测：参考条件模型的**色度** + 我们的 keep-luma 贴回 + 彩度增益。

## 为什么（`docs/评测-20261101-上色评测闭环与彩度增益.md` §5，交接 2026-11-02 §5①.1）

A/B 已经证明两条管线互补：

| 层 | 谁强 |
|---|---|
| 颜色对不对（发色/衣色） | ColorizeDiffusion（最差大簇 5~14° vs 我们 45~55°） |
| 线条锐利、不渗色 | 我们的 `composeKeepLuma`（0.006 vs 它的 0.09） |
| 够不够艳 | 两边都偏低，都要彩度增益 |

本脚本在 PC 端把这两条串起来验证第三件事：**串联是否 ≥ 单独任一个**。
串联点就是 `compose_full(原页, CD输出)` —— CD 只提供色度，亮度与细结构全部
来自原页，三重抑制（GUARD/PAPER/LINE）照常生效，所以渗色回到我们的水平。

## 对照行

| 行 | 含义 |
|---|---|
| `ours` | 现有 61MB ONNX + keep-luma |
| `ours+gain` | + 彩度增益（**现行部署口径**，`HueRef.gainRow`，mean@ch≥0.10） |
| `ours+p75` | + 彩度增益（**候选口径**，p75@pch≥0.02） |
| `cd` | CD 输出双线性拉回原页尺寸，不贴回 |
| `cd+compose` | **串联**：CD 色度 + 我们的 keep-luma |
| `cd+compose+gain` | 串联 + 现行增益 |
| `cd+compose+p75` | 串联 + 候选增益（**候选生产口径**） |

## 为什么有个 `p75` 口径

现行 `gainRow` 的目标统计是"彩度 ≥0.10 的像素的均值"。这组像素是**已经够艳的
那批**，所以比例天然接近 1（实测 ×1.08~1.30，甚至 ×1.00 不动），而整页偏淡的
中低彩像素只按同一比例被放大。改成 **p75（彩度 ≥0.02 的"有色"像素的第 75 百分位）**
后，比例能真实反映分布差距（×1.51~1.53），平均彩度 0.086 → 0.104，渗色只 +0.002，
色相完全不动。

注意 `p67`/`p69` 两个案例比例仍是 ×1.00：那两页的参考彩页本身就比目标页淡，
"比参考页更艳"时不加是**设计如此**（对齐彩页而不是对齐某个绝对阈值）。

参考色统一用案例的跨页参考页（`data/case_*/reference/0000.png`），即部署里
"选一张最相关的彩页"的口径。

用法：
  python tools/eval_hybrid.py [--out <dir>] [--cases case_p1,...] [--no-ours]
需要带 numpy/onnxruntime 的 python（本机 `Python312`）。
"""
import argparse
import glob
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from eval_colorize import (  # noqa: E402
    CH_HI, apply_gain, compose_full, lum_of, metrics, prep_and_infer, smoothstep,
    ycc_full,
)
from guided_probe import MODEL  # noqa: E402

CD_ROOT = os.environ.get(
    'CD_ROOT', r'C:/Users/17003/.zcode/workspace/default/colorize_cd')
DEFAULT_CASES = ['case_p1', 'case_p67', 'case_p68', 'case_p69']


def cd_output(case):
    hits = sorted(glob.glob(os.path.join(
        CD_ROOT, 'colorizeDiffusion', 'checkpoints', case, 'test', '**', '*.png'),
        recursive=True))
    return hits[0] if hits else None


def load_rgb(p):
    return np.asarray(Image.open(p).convert('RGB'), np.uint8)


def resize_to(a, w, h, resample=Image.BILINEAR):
    return np.asarray(Image.fromarray(a).resize((w, h), resample), np.uint8)


def apply_gain_pct(img_u8, ref_rgb, pct=75, floor=0.02, cap=1.6, abs_cap=0.10):
    """彩度增益（候选口径）：目标统计换成百分位。

    与 `HueRef.gainRow` 同形，只换"目标统计"与"本页统计"的取法：
    - 掩膜从 `ch>=0.10`（已够艳那批）降到 `ch>=0.02`（任何有色像素），
      否则测来测去都是"最艳的那批"，比例恒接近 1；
    - 统计量从均值换成 `pct` 百分位，避免少数极艳像素把目标拉高；
    - smoothstep 底 / `cap` / 绝对上限 `abs_cap` 三条护栏原样保留。
    返回 (图, 比例)。
    """
    y, cb, cr = ycc_full(img_u8.astype(np.float64))
    ch = np.hypot(cb, cr)
    _, rcb, rcr = ycc_full(ref_rgb.astype(np.float64))
    rch = np.hypot(rcb, rcr)
    ry = lum_of(ref_rgb.astype(np.float64))

    mr = (ry >= 40) & (ry <= 250) & (rch >= floor)
    m = (y >= 40) & (y <= 250) & (ch >= floor)
    if mr.sum() < 100 or m.sum() < 100:
        return img_u8, 1.0
    target = float(np.percentile(rch[mr], pct))
    cur = float(np.percentile(ch[m], pct))
    if cur <= 1e-6:
        return img_u8, 1.0
    ratio = float(np.clip(target / cur, 1.0, cap))
    g = 1.0 + (ratio - 1.0) * smoothstep(0.01, 0.04, ch)
    nch = np.minimum(ch * g, ch + abs_cap)
    s = np.where(ch > 1e-6, nch / np.maximum(ch, 1e-6), 1.0)
    ncb, ncr = cb * s, cr * s
    r = y + 1.402 * ncr * 255.0
    gg = y - 0.344136 * ncb * 255.0 - 0.714136 * ncr * 255.0
    b = y + 1.772 * ncb * 255.0
    return np.clip(np.stack([r, gg, b], -1), 0, 255).astype(np.uint8), ratio


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--out', default=os.path.join(CD_ROOT, 'hybrid_out'))
    ap.add_argument('--cases', default=','.join(DEFAULT_CASES))
    ap.add_argument('--no-ours', action='store_true', help='跳过现有 ONNX 那一侧')
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)
    cases = [c.strip() for c in args.cases.split(',') if c.strip()]

    sess = None
    if not args.no_ours:
        import onnxruntime as ort
        sess = ort.InferenceSession(MODEL, providers=['CPUExecutionProvider'])

    table = []
    for case in cases:
        gt_p = os.path.join(CD_ROOT, 'data', case, 'color', '0000.png')
        ref_p = os.path.join(CD_ROOT, 'data', case, 'reference', '0000.png')
        cd_p = cd_output(case)
        if not (os.path.exists(gt_p) and cd_p):
            print('!! %s 数据不全（cd=%s）' % (case, cd_p))
            continue

        gt = load_rgb(gt_p)
        ref = load_rgb(ref_p)
        h, w = gt.shape[:2]
        cd = resize_to(load_rgb(cd_p), w, h)

        rows, order = [], []
        if sess is not None:
            ours_u8, _ = prep_and_infer(sess, gt)
            ours = compose_full(gt, ours_u8, None)
            rows.append(('ours', ours))
            rows.append(('ours+gain', apply_gain(ours, ref)[0]))
            rows.append(('ours+p75', apply_gain_pct(ours, ref)[0]))
            order.append('ours+p75')

        cd_comp = compose_full(gt, cd, None)
        rows += [
            ('cd', cd),
            ('cd+gain', apply_gain(cd, ref)[0]),
            ('cd+compose', cd_comp),
            ('cd+compose+gain', apply_gain(cd_comp, ref)[0]),
        ]
        cd_p75, ratio = apply_gain_pct(cd_comp, ref)
        rows.append(('cd+compose+p75', cd_p75))
        order.append('cd+compose+p75')

        print('\n== %s  (%dx%d, CD 输出 %s) ==' % (case, w, h, Image.open(cd_p).size))
        print('  候选增益比例 p75 = ×%.2f' % ratio)
        print('  %-17s 色相差  最差大簇(≥10%%)     高彩彩度(出/真)  渗色' % '方法')
        for tag, arr in rows:
            mm = metrics(arr, gt)
            if mm is None:
                print('  %-17s —' % tag)
                continue
            wd, wh, wo = mm['worst']
            wtxt = '%.0f→%.0f(%.0f°)' % (wh, wo, wd) if wh is not None else '—'
            print('  %-17s %+6.1f°  %-16s %.3f / %.3f    %.3f'
                  % (tag, mm['delta'], wtxt, mm['ch_o'], mm['ch_g'], mm['bleed']))
            table.append(dict(case=case, tag=tag, delta=mm['delta'],
                              worst=wd, ch=mm['ch_o'], bleed=mm['bleed']))

        sc = lambda a: resize_to(a, w // 2, h // 2, Image.LANCZOS)
        cols = [('gt', gt)]
        d = dict(rows)
        for t in order:
            cols.append((t, d[t]))
        cols += [('cd', d['cd']), ('cd+compose', d['cd+compose'])]
        grid = np.concatenate([sc(a) for _, a in cols], 1)
        gp = os.path.join(args.out, 'hybrid_%s.png' % case)
        Image.fromarray(grid).save(gp)
        print('  网格（左→右）: %s' % ' | '.join(t for t, _ in cols))

    if not table:
        print('\n没有可用案例')
        return
    print('\n==== 汇总（四案例平均） ====')
    tags = []
    for r in table:
        if r['tag'] not in tags:
            tags.append(r['tag'])
    gt_ch = float(np.mean([r['ch'] for r in table if r['tag'] == 'ours']))  # 占位
    print('  %-17s 最差大簇  渗色    |色相差|  高彩彩度' % '方法')
    for t in tags:
        rs = [r for r in table if r['tag'] == t]
        print('  %-17s %6.1f°  %6.3f  %6.1f°   %.3f'
              % (t, np.mean([r['worst'] for r in rs]),
                 np.mean([r['bleed'] for r in rs]),
                 np.mean([abs(r['delta']) for r in rs]),
                 np.mean([r['ch'] for r in rs])))


if __name__ == '__main__':
    main()
