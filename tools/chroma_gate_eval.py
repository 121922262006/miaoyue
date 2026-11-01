# -*- coding: utf-8 -*-
"""彩度闸（COLORED_CHROMA）判据对比实验。

## 问题

现判据是「缩到 64px 宽 → 灰世界归一 → 逐像素 max-min 取均值」，阈值 30。
实测真彩页的彩度可以低到 16.1（粉彩/低饱和画风），而真黑白页的彩度噪声带
是 16~21 —— **两者重叠，不存在能分开的阈值**。后果：粉彩彩页被判成黑白页，
送去 AI 上色，原有颜色被模型色度整个替换（保亮度贴回之后更明显）。

## 本脚本要回答

有没有一个**单页就能算**的量，能把「真彩页（含粉彩）」和「黑白页」分开？
逐个量候选判据，看分离度。

候选：
  A. 现状：64px 缩略图上的平均彩度
  B. **多尺度**：m16/m64 比值。JPEG 4:2:0 的色度噪声逐像素独立，缩得越小
     平均得越干净（~1/√N）；真实颜色是空间连续的，缩了也还在。
     所以「彩度随缩小的衰减速度」本身就是一个判据。
  C. 色相集中度：只取有色的像素（chroma>t），看色相是否集中在少数几个方向。
     噪声的色相均匀铺满 360°，真实画面通常集中在几个主色。
  D. 彩度高分位（p95）而不是均值：真实色块会拉高尾部，噪声尾部也有但形状不同。

用法：
    python tools/chroma_gate_eval.py
"""
import glob
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
REAL = os.path.join(HERE, "real_samples")
GEN = os.path.join(HERE, "real_samples_gen")

# 标签：bw=真黑白（不该被跳过），col=真彩页（该被跳过）
# hr_01/hr_02 是低饱和彩页；hr_03~08 是真黑白
LABELS = {
    "hr_01": "col", "hr_02": "col",
    "hr_03": "bw", "hr_04": "bw", "hr_05": "bw",
    "hr_06": "bw", "hr_07": "bw", "hr_08": "bw",
    "bw_hatch": "bw", "bw_city": "bw", "bw_face": "bw",
    "col_school": "col", "col_street": "col", "col_park": "col",
    "pastel_room": "col",
}


def load(path):
    return Image.open(path).convert("RGB")


def thumb_grayworld(im, w):
    """缩到 w 宽 + 灰世界归一，返回 (H,W,3) float32。与 Kotlin 的 chromaOf 同口径。"""
    h = max(1, int(round(im.height * w / im.width)))
    a = np.asarray(im.resize((w, h), Image.BOX), dtype=np.float32)
    m = a.reshape(-1, 3).mean(axis=0)
    g = m.mean()
    if g <= 1:
        return a
    return a * (g / np.maximum(m, 1.0))


def chroma_mean(im, w):
    a = thumb_grayworld(im, w)
    return float((a.max(axis=2) - a.min(axis=2)).mean())


def chroma_p95(im, w):
    a = thumb_grayworld(im, w)
    c = a.max(axis=2) - a.min(axis=2)
    return float(np.percentile(c, 95))


def hue_concentration(im, w, thr):
    """有彩像素的色相集中度。

    返回 (1 - 圆方差) ∈ [0,1]：1 = 所有色相挤在一起，0 = 均匀铺满。
    权重用彩度本身（颜色越明显越算数）。
    """
    a = thumb_grayworld(im, w)
    r, g, b = a[:, :, 0], a[:, :, 1], a[:, :, 2]
    mx = a.max(axis=2)
    mn = a.min(axis=2)
    c = mx - mn
    mask = c > thr
    if mask.sum() < 8:
        return 0.0
    d = np.maximum(c[mask], 1e-6)
    rr, gg, bb = r[mask], g[mask], b[mask]
    hue = np.where(
        mx[mask] == rr, ((gg - bb) / d) % 6.0,
        np.where(mx[mask] == gg, (bb - rr) / d + 2.0, (rr - gg) / d + 4.0),
    ) * 60.0
    ang = np.deg2rad(hue)
    wgt = c[mask]
    s = (wgt * np.sin(ang)).sum() / wgt.sum()
    co = (wgt * np.cos(ang)).sum() / wgt.sum()
    return float(np.hypot(s, co))


def measure(path):
    im = load(path)
    out = {}
    for w in (64, 32, 16, 8):
        out["m%d" % w] = chroma_mean(im, w)
    out["p95_64"] = chroma_p95(im, 64)
    # 衰减比：缩到 16 后还剩多少（噪声会掉得很快，真实颜色几乎不掉）
    out["ratio"] = out["m16"] / out["m64"] if out["m64"] > 0.5 else 0.0
    out["ratio8"] = out["m8"] / out["m64"] if out["m64"] > 0.5 else 0.0
    out["hue_hi"] = hue_concentration(im, 64, 40)
    out["hue_lo"] = hue_concentration(im, 64, 20)
    return out


def main():
    files = []
    for pat in ("hr_0*.*", "hr_1*.*"):
        files += glob.glob(os.path.join(REAL, pat))
    files += glob.glob(os.path.join(GEN, "*.png"))
    files = sorted(f for f in files if os.path.basename(f).split(".")[0] in LABELS)

    rows = []
    for f in files:
        name = os.path.basename(f).split(".")[0]
        r = measure(f)
        r["name"] = name
        r["lab"] = LABELS[name]
        rows.append(r)
        print(".", end="", flush=True)
    print()

    cols = ["m64", "m32", "m16", "m8", "ratio", "ratio8", "p95_64", "hue_hi", "hue_lo"]
    print("\n%-12s %-4s %s" % ("name", "lab", " ".join("%7s" % c for c in cols)))
    for r in rows:
        print("%-12s %-4s %s" % (r["name"], r["lab"],
                                 " ".join("%7.2f" % r[c] for c in cols)))

    print("\n=== 分离度（bw 最大值 vs col 最小值，越大越好；>0 才算分得开）===")
    for c in cols:
        bw = [r[c] for r in rows if r["lab"] == "bw"]
        co = [r[c] for r in rows if r["lab"] == "col"]
        gap = min(co) - max(bw)
        mark = "  OK" if gap > 0 else ""
        print("%-8s bw max=%7.2f (%s)   col min=%7.2f (%s)   gap=%+7.2f%s" % (
            c, max(bw), max((r for r in rows if r["lab"] == "bw"), key=lambda x: x[c])["name"],
            min(co), min((r for r in rows if r["lab"] == "col"), key=lambda x: x[c])["name"],
            gap, mark))

    # 组合判据：ratio 低 = 噪声；再看 m64 有没有超过某个下限
    print("\n=== 组合判据：ratio < R 判 bw，否则看 m64 ===")
    for R in (0.4, 0.5, 0.6, 0.7):
        ok = True
        for r in rows:
            pred_col = not (r["ratio"] < R)
            if pred_col != (r["lab"] == "col"):
                ok = False
                print("  R=%.1f 误判 %s（lab=%s ratio=%.2f m64=%.1f）" % (
                    R, r["name"], r["lab"], r["ratio"], r["m64"]))
        if ok:
            print("  R=%.1f 全对" % R)


if __name__ == "__main__":
    main()
