#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""上色评测闭环：拿书内**彩页的线稿**喂模型，作者原色当真值。

## 为什么需要（2026-11-01）

判断上色好坏目前只有 hue_stats 代理指标 + 人眼，换模型/改校准全靠感觉。
本脚本建一个小闭环：书里的彩页（封面/插画）本身就是"作者上过色的黑白页"——
把它的灰度当线稿输入模型（部署时这一步喂的就是黑白页），作者原色当真值，
**其它彩页当参考**（与部署一致：校准只看得见别的彩页，看不见真值页）。

这样每次改动都在同一组案例上量化，四个方法同台：

| 方法 | 含义 |
|---|---|
| `raw` | 模型输出原样（不贴回）—— 模型自身的色板 |
| `compose` | keep-luma 贴回（= 现状关闭校准） |
| `single` | compose + **忠实仿真**现行 `HueRef.paintRow` 单色校准（含 p99 闸门/三道 skip 闸） |
| `palette` | compose + **k-means 色板迁移**（新方案：逐簇色相旋转，保留逐像素彩度幅值） |

指标（都在真值页的高彩区上算）：
- 彩度加权圆均值色相差（主指标，与既有文档口径一致）
- k=4 簇逐簇色相差（发色/肤色/衣色分 开 看，single 方案的死穴在这里现形）
- 高彩区平均彩度（涂得淡不淡）
- 渗色：Y<70 暗部像素上的平均彩度（越小越干净）

用法：
  python tools/eval_colorize.py --book <cbz> [--out <dir>] [--k 4]

注意：compose 在**整页分辨率**复刻部署口径（色度 512 上采到全页再抑制重组），
指标在全页分辨率上与真值比。模型/预处理与 `guided_probe.py` 同口径。
"""
import argparse
import math
import os
import sys
import zipfile
import io

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from guided_probe import (  # noqa: E402
    MODEL, auto_levels, coeffs, fmt, hue_stats, upsample_bilinear, ycc_from_u8,
    box_filter, guard_table, paper_table, line_table, DET_R,
)

# ---- 与 HueRef.kt 对齐的常量（仿真现行校准用） ----
HI_LO, MAX_CH = 0.13, 0.20          # 参考色提取的彩度门 / 参考色彩度上限
GATE_REL, GATE_MIN, GATE_MAX = 0.50, 0.10, 0.12
GATE_SPAN = 0.02
MIN_DELTA_DEG, MAX_HI_FRAC, MAX_BAND_DEG = 60.0, 0.12, 75.0
BINS = 24
CH_HI = 0.10                         # 评测口径的高彩下限（全文档统一用它算指标）


# ---------------------------------------------------------------- 基础工具
def lum_of(a):
    return 0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]


def ycc_full(a):
    """float RGB(0..255) → (Y, Cb, Cr ±0.5)。"""
    y = lum_of(a)
    cb = (-0.168736 * a[..., 0] - 0.331264 * a[..., 1] + 0.5 * a[..., 2]) / 255.0
    cr = (0.5 * a[..., 0] - 0.418688 * a[..., 1] - 0.081312 * a[..., 2]) / 255.0
    return y, cb, cr


def circ_mean_deg(cb, cr, w):
    s = np.sin(np.radians(np.arctan2(cr, cb))) * w
    c = np.cos(np.radians(np.arctan2(cr, cb))) * w
    return math.degrees(math.atan2(s.mean(), c.mean())) % 360.0


def ang_diff(a, b):
    return (a - b + 180.0) % 360.0 - 180.0


def kmeans_cbcr(cb, cr, k, iters=40):
    """(Cb,Cr) 平面上的确定性 k-means：按色相分位播种，避免随机性。"""
    x = np.stack([cb, cr], 1)
    ang = np.degrees(np.arctan2(cr, cb)) % 360.0
    centers = []
    for q in np.linspace(0.0, 360.0, k, endpoint=False) + 180.0 / k:
        d = np.minimum((ang - q) % 360.0, (q - ang) % 360.0)
        centers.append(x[int(np.argmin(d))])
    centers = np.array(centers, float)
    lab = np.zeros(len(x), np.int32)
    for _ in range(iters):
        d = ((x[:, None, :] - centers[None, :, :]) ** 2).sum(-1)
        new = d.argmin(1)
        if (new == lab).all():
            break
        lab = new
        for j in range(k):
            m = lab == j
            if m.any():
                centers[j] = x[m].mean(0)
    return lab, centers


def clusters_of(cb, cr, y, k):
    """高彩像素 → [(hue, weight, mean_ch, mean_y)]，按 weight 降序。"""
    lab, centers = kmeans_cbcr(cb, cr, k)
    out = []
    for j in range(k):
        m = lab == j
        if not m.any() or m.mean() < 0.03:      # <3% 的碎簇丢掉
            continue
        hue = math.degrees(math.atan2(centers[j][1], centers[j][0])) % 360.0
        out.append(dict(hue=hue, w=float(m.mean()), ch=float(np.hypot(cb[m], cr[m]).mean()),
                        y=float(y[m].mean())))
    out.sort(key=lambda d: -d['w'])
    return out


# ---------------------------------------------------------------- 部署管线复刻
def prep_and_infer(sess, page_rgb):
    """彩页 → 灰度 → 模型 → u8 小图（与 app/guided_probe 同口径）。"""
    g = lum_of(page_rgb.astype(np.float64))
    h, w = g.shape
    s = min(1.0, 512.0 / max(w, h))
    tw = max(32, int(round(w * s / 32.0)) * 32)
    th = max(32, int(round(h * s / 32.0)) * 32)
    g_small = np.asarray(Image.fromarray(g.astype(np.uint8)).resize((tw, th), Image.LANCZOS),
                         np.float64) / 255.0
    g_in = auto_levels(g_small.copy()).astype(np.float32)
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g_in
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0][0]
    u8 = (np.clip(out.transpose(1, 2, 0), 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)
    return u8, g_small


def compose_full(src_rgb, colored_u8, gray_small):
    """keep-luma 贴回，整页分辨率（composeKeepLuma 的 numpy 复刻，rect=整页）。"""
    rh, rw = src_rgb.shape[:2]
    dh, dw = colored_u8.shape[:2]
    _, cb_low, cr_low = ycc_from_u8(colored_u8)

    sy = np.clip(((np.arange(dw) + 0.5) * rw / dw).astype(np.int32), 0, rw - 1)
    sx = np.clip(((np.arange(dh) + 0.5) * rh / dh).astype(np.int32), 0, rh - 1)
    samp = src_rgb.astype(np.float64)[sx][:, sy]
    guide = (lum_of(samp) / 255.0).astype(np.float32)

    a_cb, b_cb = coeffs(guide, cb_low.astype(np.float32), 5, 1e-4)
    a_cr, b_cr = coeffs(guide, cr_low.astype(np.float32), 5, 1e-4)

    lum = lum_of(src_rgb.astype(np.float64))
    g_full = (lum / 255.0).astype(np.float32)
    li = np.clip(lum.astype(np.int32), 0, 255)
    det = np.clip((box_filter(g_full, DET_R) * 255.0 - lum).astype(np.int32), 0, 255)
    k = guard_table()[li] * paper_table()[li] * line_table()[det]

    cbf = upsample_bilinear(a_cb, rw, rh) * g_full + upsample_bilinear(b_cb, rw, rh)
    crf = upsample_bilinear(a_cr, rw, rh) * g_full + upsample_bilinear(b_cr, rw, rh)
    cb, cr = cbf * 255.0 * k, crf * 255.0 * k
    r = lum + 1.402 * cr
    g = lum - 0.344136 * cb - 0.714136 * cr
    b = lum + 1.772 * cb
    return np.clip(np.stack([r, g, b], -1), 0, 255).astype(np.uint8)


def ref_single_hue(ref_rgb):
    """现行 refFrom 的复刻：高彩(≥0.13)像素的彩度加权均值，幅值 clamp 0.20。"""
    _, cb, cr = ycc_full(ref_rgb.astype(np.float64))
    ch = np.hypot(cb, cr)
    m = ch >= HI_LO
    if m.sum() < 50:
        return None
    wsum = ch[m].sum()
    cbm, crm = (cb[m] * ch[m]).sum() / wsum, (cr[m] * ch[m]).sum() / wsum
    mag = math.hypot(cbm, crm)
    if mag > MAX_CH:
        cbm, crm = cbm * MAX_CH / mag, crm * MAX_CH / mag
    return cbm, crm


def apply_single(img_u8, ref):
    """HueRef 三道闸 + paintRow 的忠实仿真。返回 (新图, 说明)。"""
    y, cb, cr = ycc_full(img_u8.astype(np.float64))
    ch = np.hypot(cb, cr)
    ymask = (y >= 40) & (y <= 250)

    # ① p99 → 闸门
    valid = ch[ymask]
    p99 = np.quantile(valid, 0.99) if valid.size else 0.0
    lo = float(np.clip(GATE_REL * p99, GATE_MIN, GATE_MAX))

    # ② 主峰直方图 + 三道 skip 闸（峰值/段宽/高彩占比/色差）
    m = ymask & (ch >= lo)
    frac_fixed = float((ymask & (ch >= HI_LO)).mean())
    if not m.any():
        return img_u8, 'skip:闸门内无像素'
    ang = np.degrees(np.arctan2(cr[m], cb[m])) % 360.0
    hist = np.zeros(BINS)
    for a in ang:
        hist[int(a // (360.0 / BINS))] += 1
    if hist.sum() <= 0:
        return img_u8, 'skip:直方图空'
    hist /= hist.sum()
    peak = int(hist.argmax())
    peak_deg = (peak + 0.5) * 360.0 / BINS
    ref_deg = math.degrees(math.atan2(ref[1], ref[0])) % 360.0
    delta = ang_diff(ref_deg, peak_deg)
    thr = 0.4 * hist[peak]
    band = 1
    for d in range(1, BINS // 2):
        if hist[(peak - d) % BINS] >= thr:
            band += 1
        if hist[(peak + d) % BINS] >= thr:
            band += 1
    if frac_fixed > MAX_HI_FRAC:
        return img_u8, 'skip:整页色调%.0f%%' % (frac_fixed * 100)
    if band * 15.0 > MAX_BAND_DEG:
        return img_u8, 'skip:主峰段太宽'
    if abs(delta) < MIN_DELTA_DEG:
        return img_u8, 'skip:色差只有%.0f°' % abs(delta)

    # ③ paintRow：ch>lo 的像素整向量向参考色插值（smoothstep，span=0.02）
    t = np.clip((ch - lo) / GATE_SPAN, 0.0, 1.0)
    w = t * t * (3.0 - 2.0 * t)
    paint = ymask & (ch > lo) & (w > 0)
    ncb = cb * (1 - w) + ref[0] * w
    ncr = cr * (1 - w) + ref[1] * w
    r = y + 1.402 * ncr * 255.0
    g = y - 0.344136 * ncb * 255.0 - 0.714136 * ncr * 255.0
    b = y + 1.772 * ncb * 255.0
    out = np.clip(np.stack([r, g, b], -1), 0, 255).astype(np.uint8)
    return out, '涂%.1f%% 主峰%.0f° Δ%.0f°' % (paint.mean() * 100, peak_deg, delta)


def apply_palette(img_u8, ref_rgb, k=4):
    """k-means 色板迁移：逐簇色相旋转，保留逐像素彩度幅值与亮度。"""
    y, cb, cr = ycc_full(img_u8.astype(np.float64))
    ch = np.hypot(cb, cr)
    m_out = (y >= 40) & (y <= 250) & (ch >= CH_HI)
    if m_out.sum() < 100:
        return img_u8, 'skip:高彩像素不足'

    _, rcb, rcr = ycc_full(ref_rgb.astype(np.float64))
    rch = np.hypot(rcb, rcr)
    ry = lum_of(ref_rgb.astype(np.float64))
    m_ref = rch >= CH_HI
    if m_ref.sum() < 100:
        return img_u8, 'skip:参考页高彩不足'

    oc = clusters_of(cb[m_out], cr[m_out], y[m_out], k)
    rc = clusters_of(rcb[m_ref], rcr[m_ref], ry[m_ref], k)
    if not oc or not rc:
        return img_u8, 'skip:簇退化'

    # 每个输出簇 → 色相最近的参考簇 → 簇级旋转角
    delta = np.zeros(256)
    used = set()
    for o in oc:
        best, bd = None, 1e9
        for i, r in enumerate(rc):
            d = abs(ang_diff(r['hue'], o['hue']))
            if d < bd and i not in used:
                best, bd = i, d
        if best is not None:
            used.add(best)
            delta[int(round(o['hue'] / 1.5)) % 256] = ang_diff(rc[best]['hue'], o['hue'])

    # 逐像素：归到最近的输出簇，旋转色相（幅值不动）
    lab, centers = kmeans_cbcr(cb[m_out], cr[m_out], k)
    rot = np.zeros(m_out.sum())
    for j in range(k):
        if not (lab == j).any():
            continue
        hue = math.degrees(math.atan2(centers[j][1], centers[j][0])) % 360.0
        rot[lab == j] = delta[int(round(hue / 1.5)) % 256]

    ang = np.degrees(np.arctan2(cr[m_out], cb[m_out])) + rot
    mag = ch[m_out]
    ncb, ncr = np.copy(cb), np.copy(cr)
    rad = np.radians(ang)
    ncb[m_out] = np.cos(rad) * mag
    ncr[m_out] = np.sin(rad) * mag
    r = y + 1.402 * ncr * 255.0
    g = y - 0.344136 * ncb * 255.0 - 0.714136 * ncr * 255.0
    b = y + 1.772 * ncb * 255.0
    out = np.clip(np.stack([r, g, b], -1), 0, 255).astype(np.uint8)
    return out, '转%d簇 %.0f°→%.0f°' % (len(oc), oc[0]['hue'], rc[0]['hue'])


def apply_palette_v2(img_u8, ref_rgb, k=4):
    """色板迁移 v2：三先验匹配 + 兼容性护栏 + 限幅旋转。

    v1 的教训（页 1 把粉发转成绿发、worst 54°→90°）：裸色相近邻匹配不管
    幅值和亮度 —— 一个"彩度差 4 倍"的配对转出来就是妖色。v2 规则：
    - 匹配代价 = |Δhue| + 幅值惩罚(|log2 比| ×40°) + 亮度惩罚(ΔY/255 ×100°)
    - **护栏**：|Δhue|>90° 或幅值比超出 [0.5,2] 或 |ΔY|>80 的配对**不转**
      （宁可保持模型原色，也不制造错误的确信）
    - 旋转角限幅 ±75°
    """
    y, cb, cr = ycc_full(img_u8.astype(np.float64))
    ch = np.hypot(cb, cr)
    m_out = (y >= 40) & (y <= 250) & (ch >= CH_HI)
    if m_out.sum() < 100:
        return img_u8, 'skip:高彩像素不足'

    _, rcb, rcr = ycc_full(ref_rgb.astype(np.float64))
    rch = np.hypot(rcb, rcr)
    ry = lum_of(ref_rgb.astype(np.float64))
    m_ref = rch >= CH_HI
    if m_ref.sum() < 100:
        return img_u8, 'skip:参考页高彩不足'

    oc = clusters_of(cb[m_out], cr[m_out], y[m_out], k)
    rc = clusters_of(rcb[m_ref], rcr[m_ref], ry[m_ref], k)
    if not oc or not rc:
        return img_u8, 'skip:簇退化'

    # 全配对代价 → 全局贪心（低代价先用），再用护栏过滤
    cand = []
    for i, o in enumerate(oc):
        for j, r in enumerate(rc):
            dh = abs(ang_diff(r['hue'], o['hue']))
            mag = abs(math.log2(max(r['ch'], 1e-4) / max(o['ch'], 1e-4)))
            dy = abs(r['y'] - o['y']) / 255.0
            cand.append((dh + mag * 40.0 + dy * 100.0, i, j, dh, mag, dy))
    cand.sort()
    used_o, used_r, rot = set(), set(), {}
    for cost, i, j, dh, mag, dy in cand:
        if i in used_o or j in used_r:
            continue
        used_o.add(i)
        used_r.add(j)
        if dh > 90.0 or mag > 1.0 or dy > 80.0 / 255.0:
            continue                                  # 护栏：不兼容就不转
        d = ang_diff(rc[j]['hue'], oc[i]['hue'])
        rot[i] = max(-75.0, min(75.0, d))

    lab, centers = kmeans_cbcr(cb[m_out], cr[m_out], k)
    delta = np.zeros(m_out.sum())
    for j in range(k):
        m = lab == j
        if not m.any():
            continue
        hue = math.degrees(math.atan2(centers[j][1], centers[j][0])) % 360.0
        d = rot.get(j)
        if d is None:                                  # 簇心属于哪个输出簇就用哪个的旋转
            best = min(oc, key=lambda o: abs(ang_diff(o['hue'], hue)))
            d = rot.get(oc.index(best), 0.0)
        delta[m] = d

    ang = np.degrees(np.arctan2(cr[m_out], cb[m_out])) + delta
    mag = ch[m_out]
    ncb, ncr = np.copy(cb), np.copy(cr)
    rad = np.radians(ang)
    ncb[m_out] = np.cos(rad) * mag
    ncr[m_out] = np.sin(rad) * mag
    r = y + 1.402 * ncr * 255.0
    g = y - 0.344136 * ncb * 255.0 - 0.714136 * ncr * 255.0
    b = y + 1.772 * ncb * 255.0
    out = np.clip(np.stack([r, g, b], -1), 0, 255).astype(np.uint8)
    nrot = sum(1 for i in used_o if i in rot)
    return out, '转%d/%d簇（护栏拦下%d）' % (nrot, len(oc), len(used_o) - nrot)


# ---------------------------------------------------------------- 指标
def smoothstep(e0, e1, x):
    t = np.clip((x - e0) / max(e1 - e0, 1e-6), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def apply_gain(img_u8, ref_rgb, cap=1.6):
    """彩度增益：把高彩区平均彩度对齐参考页（色相中性的幅值缩放，hue 不动）。

    与 App 端 HueRef.gainRow 同语义（2026-11-01 对齐）：
    - 平滑底 smoothstep(0.01, 0.04)：纸白/黑线残余（ch<0.01）一点不动；
    - 绝对上限 +0.10：任何像素最多加这么多，防模型偶发过艳像素冲成霓虹。
    """
    y, cb, cr = ycc_full(img_u8.astype(np.float64))
    ch = np.hypot(cb, cr)

    _, rcb, rcr = ycc_full(ref_rgb.astype(np.float64))
    rch = np.hypot(rcb, rcr)
    ry = lum_of(ref_rgb.astype(np.float64))
    mr = (ry >= 40) & (ry <= 250) & (rch >= CH_HI)
    m = (y >= 40) & (y <= 250) & (ch >= CH_HI)
    if m.sum() < 100 or mr.sum() < 100:
        return img_u8, 'skip:高彩像素不足'
    target = float(rch[mr].mean())
    cur = float(ch[m].mean())
    gain = float(np.clip(target / max(cur, 1e-6), 1.0, cap))
    g = 1.0 + (gain - 1.0) * smoothstep(0.01, 0.04, ch)
    nch = np.minimum(ch * g, ch + 0.10)
    s = np.where(ch > 1e-6, nch / np.maximum(ch, 1e-6), 1.0)
    ncb, ncr = cb * s, cr * s
    r = y + 1.402 * ncr * 255.0
    gg = y - 0.344136 * ncb * 255.0 - 0.714136 * ncr * 255.0
    b = y + 1.772 * ncb * 255.0
    out = np.clip(np.stack([r, gg, b], -1), 0, 255).astype(np.uint8)
    return out, '增益×%.2f（%.3f→%.3f）' % (gain, cur, target)


def metrics(out_u8, gt_u8):
    yo, cbo, cro = ycc_full(out_u8.astype(np.float64))
    yg, cbg, crg = ycc_full(gt_u8.astype(np.float64))
    chg = np.hypot(cbg, crg)
    m = (yg >= 40) & (yg <= 250) & (chg >= CH_HI)          # 真值高彩区
    if m.sum() < 100:
        return None
    hue_o = circ_mean_deg(cbo[m], cro[m], chg[m])
    hue_g = circ_mean_deg(cbg[m], crg[m], chg[m])
    cho = float(np.hypot(cbo[m], cro[m]).mean())
    bleed = float(np.hypot(cbo, cro)[yo < 70].mean()) if (yo < 70).any() else 0.0
    gc = clusters_of(cbg[m], crg[m], yg[m], 4)
    oc = clusters_of(cbo[m], cro[m], yo[m], 4)
    # 真值簇 ↔ 输出簇按色相近邻贪心配对（占比排序会配错对象）
    pairs, used = [], set()
    for gcl in gc:
        best, bd = None, 1e9
        for j, ocl in enumerate(oc):
            d = abs(ang_diff(ocl['hue'], gcl['hue']))
            if d < bd and j not in used:
                best, bd = j, d
        if best is not None:
            used.add(best)
            pairs.append((gcl, oc[best]))
        else:
            pairs.append((gcl, None))
    # ★ 区域级口径：页级圆均值会被大面积背景主导（页1 的教训 —— 头发错了
    #   背景对了，均值照样 +1°）。补"最差大簇"（真值占比 ≥10% 的簇里最大的
    #   色相差）与逐簇彩度差，这两个才是用户肉眼看到的层。
    big = [(gcl, ocl) for gcl, ocl in pairs if gcl['w'] >= 0.10 and ocl is not None]
    worst = max((abs(ang_diff(ocl['hue'], gcl['hue'])), gcl['hue'], ocl['hue'])
                for gcl, ocl in big) if big else (0.0, None, None)
    return dict(hue_o=hue_o, hue_g=hue_g, delta=ang_diff(hue_o, hue_g),
                ch_o=cho, ch_g=float(chg[m].mean()), bleed=bleed,
                worst=worst, pairs=pairs)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--book', required=True)
    ap.add_argument('--out', default=None)
    ap.add_argument('--k', type=int, default=4)
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(MODEL, providers=['CPUExecutionProvider'])

    z = zipfile.ZipFile(args.book)
    names = sorted(n for n in z.namelist()
                   if n.lower().endswith(('.jpg', '.png', '.jpeg', '.webp')))
    pages = []
    for i, n in enumerate(names):
        im = Image.open(io.BytesIO(z.read(n))).convert('RGB')
        a = np.asarray(im.resize((160, 226)), np.float64)
        _, cb, cr = ycc_full(a)
        if (np.hypot(cb, cr) >= CH_HI).mean() > 0.08:
            pages.append((i, n))
    print('彩页:', ['页%d' % (i + 1) for i, _ in pages])

    os.makedirs(args.out or os.path.join(os.path.dirname(args.book), 'eval_out'), exist_ok=True)
    outdir = args.out or os.path.join(os.path.dirname(args.book), 'eval_out')

    for gi, (idx, name) in enumerate(pages):
        gt = np.asarray(Image.open(io.BytesIO(z.read(name))).convert('RGB'), np.uint8)
        # 参考页 = 其它彩页的并集（部署口径：校准看不见真值页自己）
        refs = [np.asarray(Image.open(io.BytesIO(z.read(n2))).convert('RGB'), np.uint8)
                for j, n2 in pages if j != idx]
        ref_rgb = np.concatenate([r.reshape(-1, 3) for r in refs], 0).reshape(1, -1, 3)

        u8, _ = prep_and_infer(sess, gt)
        # raw 也放到全页分辨率再比（它就是不贴回时的展示形态：双线性放大）
        raw_full = np.asarray(Image.fromarray(u8).resize((gt.shape[1], gt.shape[0]),
                                                         Image.BILINEAR), np.uint8)
        comp = compose_full(gt, u8, None)
        # ★ 镜像 App 端顺序：彩度增益在前、色相校准在后（bookCalibrate 的注释）
        gain, note_g = apply_gain(comp, ref_rgb)
        single, note_s = apply_single(gain, ref_single_hue(ref_rgb))
        palette, note_p = apply_palette(gain, ref_rgb, args.k)
        palette2, note_p2 = apply_palette_v2(gain, ref_rgb, args.k)

        rows = []
        for tag, arr in (('raw', raw_full), ('compose', comp), ('gain', gain),
                         ('single', single), ('palette1', palette), ('palette2', palette2)):
            mm = metrics(arr, gt)
            if mm is None:
                continue
            rows.append((tag, mm))
        print('\n== 真值页%d（%s） 参考=其它彩页并集 ==' % (idx + 1, name))
        print('  single: %s | palette1: %s | palette2: %s | gain: %s'
              % (note_s, note_p, note_p2, note_g))
        print('  %-9s 色相差  最差大簇(≥10%%)       高彩彩度(出/真)  渗色' % '方法')
        for tag, mm in rows:
            wd, wh, wo = mm['worst']
            wtxt = '%.0f→%.0f(%.0f°)' % (wh, wo, wd) if wh is not None else '—'
            print('  %-9s %+6.1f°  %-16s  %.3f / %.3f    %.3f'
                  % (tag, mm['delta'], wtxt, mm['ch_o'], mm['ch_g'], mm['bleed']))

        if args.out is not False:
            h, w = gt.shape[:2]
            small = lambda a: np.asarray(Image.fromarray(a).resize((w // 2, h // 2)))
            grid = np.concatenate([small(raw_full), small(comp), small(gain),
                                   small(single), small(palette), small(palette2),
                                   small(gt)], 1)
            Image.fromarray(grid).save(os.path.join(outdir, 'case_p%d.png' % (idx + 1)))


if __name__ == '__main__':
    main()
