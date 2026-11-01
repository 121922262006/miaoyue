# -*- coding: utf-8 -*-
"""验证「Fast Guided Filter」与全分辨率导向滤波等价 —— 决定 Kotlin 端怎么实现。

## 为什么要这个

导向滤波要拿**全分辨率亮度**当引导，色度边界才能吸附到线稿上。
但朴素的实现要在全分辨率上开一堆 Float 数组：

    832x1216 = 1.0 MP → 每个 Float 数组 4 MB，要好几个，还能接受
    2000x3000 = 6.0 MP → 每个 24 MB，导向滤波内部要 6~8 个 → **150 MB+**
    8 MP（ColorizeBackend.MAX_SOURCE_PIXELS）→ 直接 OOM

He & Sun 2015 的 Fast Guided Filter 给了标准解法：
**在低分辨率上算线性系数 a/b，上采样 a/b 后再乘全分辨率引导**：

    q(p) = a↑(p)·I_full(p) + b↑(p)

因为 `a`、`b` 是"局部线性模型"的系数，本身是低频的，低分辨率算不影响；
而 `I_full` 是全分辨率的，边缘吸附一点不损失。

★ 关键：低分辨率算 a/b 时，引导也要用**同一分辨率**的（把 src 缩下来）。
  如果拿低分辨率色度去配全分辨率引导，方差/协方差对不上，a 会离谱。

## 本脚本量什么

同一个推理结果，几种接法，比 edgeAlign / cTV / bleed / paper：

  FULL  全分辨率导向滤波（PC 上能跑，手机上内存不允许）—— 参照
  FAST  低分辨率算 a/b + 全分辨率应用（手机上要用的），扫不同 r_low
  BIL   纯双线性（0.13.46 的现状）—— 下限

## 实测结论（2026-11-01）

FAST **不是** FULL 的近似，而是**更好**：三页平均 edgeAlign 0.683 vs 0.613，
BIL 只有 0.538。原因是全分辨率上 `a` 的估计不可信 —— 色度是全分辨率下的
双线性放大结果，本身已经平滑，它与全分辨率亮度的高频分量几乎不相关，
`cov(I,P)/var(I)` 就在噪声里晃；而低分辨率上色度与引导同源同尺寸，协方差有意义。

所以「低分辨率算系数」不只是省内存，还是**更对的估计方式**。

用法：
    python tools/fast_guided_check.py
"""
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import colorize_quality_eval as Q  # noqa: E402

GEN = os.path.join(HERE, "real_samples_gen")
PAGES = ["col_school", "col_street", "col_park"]
R_FULL = 12
EPS = 1e-4


def fast_guided(guide_full, src_low, guide_low, r_low, r_up, eps):
    """Fast Guided Filter。

    guide_full : (H,W) 全分辨率引导（0..1）
    src_low    : (h,w) 低分辨率待滤波信号（色度）
    guide_low  : (h,w) 低分辨率引导
    r_low      : 低分辨率上的滤波半径
    r_up       : 上采样用的双线性（PIL 的 resize 尺寸取 guide_full 的形状）

    返回 (H,W)：q = a↑·guide_full + b↑
    """
    mI = Q.box_filter(guide_low, r_low)
    mP = Q.box_filter(src_low, r_low)
    corrI = Q.box_filter(guide_low * guide_low, r_low)
    corrIP = Q.box_filter(guide_low * src_low, r_low)
    varI = corrI - mI * mI
    covIP = corrIP - mI * mP
    a = covIP / (varI + eps)
    b = mP - a * mI
    a = Q.box_filter(a, r_low)
    b = Q.box_filter(b, r_low)

    size = (guide_full.shape[1], guide_full.shape[0])
    a_up = np.asarray(Image.fromarray(a.astype(np.float32), "F").resize(size, Image.BILINEAR))
    b_up = np.asarray(Image.fromarray(b.astype(np.float32), "F").resize(size, Image.BILINEAR))
    return a_up * guide_full + b_up


def main():
    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])

    # r_low 的候选：低分辨率上的半径。全分辨率 r=12 对应 r_low≈5，
    # 但既然 FAST 的 a/b 估计更可信，半径就该重新扫一遍而不是照搬。
    R_LOWS = [3, 5, 7, 9, 12, 16, 20]
    keys = ["BIL"] + ["FAST r=%d" % r for r in R_LOWS] + ["FULL r=12"]
    cols = ["edgeAlign", "cTV", "bleed", "paper", "meanC", "corr"]
    agg = {k: [] for k in keys}
    saved = {}

    for name in PAGES:
        gt = Image.open(os.path.join(GEN, name + ".png")).convert("RGB")
        bw = Q.desaturate(gt)
        inp, (tw, th) = C.prep(bw.convert("L"), 512)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")

        y_full, cb_full, cr_full = Q.ycc_planes(bw, small, gt.size)
        # 低分辨率引导：把黑白页缩到推理尺寸（与 small 同尺寸）
        guide_low = np.asarray(
            bw.convert("L").resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        rgb_small = np.asarray(small, np.float32)
        _, cb_low, cr_low = C.ycc(rgb_small)
        cb_low = cb_low / 255.0
        cr_low = cr_low / 255.0

        print("\n=== %s %dx%d  推理 %dx%d ===" % (name, gt.width, gt.height, tw, th))
        print("%-12s %9s %7s %7s %7s %7s %6s" % (
            ("接法",) + tuple(cols)))

        outs = {}
        outs["BIL"] = Q.recombine(
            y_full, *Q.paper_protect(y_full, cb_full, cr_full, lo=0.95))
        for r in R_LOWS:
            outs["FAST r=%d" % r] = Q.recombine(
                y_full, *Q.paper_protect(
                    y_full,
                    fast_guided(y_full, cb_low, guide_low, r, 0, EPS),
                    fast_guided(y_full, cr_low, guide_low, r, 0, EPS), lo=0.95))
        outs["FULL r=12"] = Q.recombine(
            y_full, *Q.paper_protect(
                y_full, Q.guided_filter(y_full, cb_full, R_FULL, EPS),
                Q.guided_filter(y_full, cr_full, R_FULL, EPS), lo=0.95))

        # 参照色度：未滤波的模型输出（只做暗部抑制与纸白保护，不做导向滤波）
        ref_rgb = outs["BIL"]
        ref_y, ref_cb, ref_cr = C.ycc(np.asarray(ref_rgb, np.float32) / 255.0)
        ref_chroma = np.hypot(ref_cb, ref_cr)

        for k in keys:
            m = Q.metrics(outs[k], bw, ref_chroma=ref_chroma)
            for kk in cols:
                agg[k].append(m[kk])
            print("%-12s %9.3f %7.3f %7.3f %7.3f %7.4f %6.3f" % (
                k, m["edgeAlign"], m["cTV"], m["bleed"], m["paper"],
                m["meanC"], m["corr"]))
        saved[name] = (bw, outs)

    print("\n=== 三页平均 ===")
    print("%-12s %9s %7s %7s %7s %7s %6s" % (("接法",) + tuple(cols)))
    for k in keys:
        v = agg[k]
        n = len(PAGES)
        print("%-12s %9.3f %7.3f %7.3f %7.3f %7.4f %6.3f" % (
            k,
            sum(v[0::6]) / n, sum(v[1::6]) / n, sum(v[2::6]) / n,
            sum(v[3::6]) / n, sum(v[4::6]) / n, sum(v[5::6]) / n))

    print("""
判读
----
* edgeAlign ↑ 好，但**可以作弊**（把色度做成亮度的线性函数就能冲到 1）。
* meanC 掉 = 色被洗掉；corr 掉 = 色被重画成另一套。两个都要守住。
  → 只在 meanC / corr 不掉的范围内挑 edgeAlign 最高的那个。
""")

    best = max((k for k in keys if k.startswith("FAST")),
               key=lambda k: sum(agg[k][0::6]))
    print("→ FAST 里 edgeAlign 最高的是 %s" % best)

    # 视觉：col_school（校园页，色块边界最清楚）放大 4 倍，三档半径 + 现状
    bw, outs = saved["col_school"]
    box = C.pick_crop(bw.convert("L"), 200, 160)
    tiles = [("BIL(现状)", Image.fromarray(outs["BIL"], "RGB")),
             ("FAST r=5", Image.fromarray(outs["FAST r=5"], "RGB")),
             ("FAST r=12", Image.fromarray(outs["FAST r=12"], "RGB")),
             ("FULL r=12", Image.fromarray(outs["FULL r=12"], "RGB"))]
    Q.save_montage(tiles, box, 4.0, os.path.join(Q.OUT_DIR, "fast_guided_cmp.png"))


if __name__ == "__main__":
    main()
