# -*- coding: utf-8 -*-
"""量「同色区域内部的色斑 / 雾状渐变」—— 这是"廉价感"剩下的最后一条。

## 为什么已有的指标抓不到它

`edgeAlign` 只看**边界**对不对得上线稿；`cTV` 是整页色度梯度的均值，边界锐利
也会把它抬高，分不清"边缘锐利"和"内部有斑"。而"色斑"的定义是：

> **亮度是平的，色度却在变。**

一块皮肤上，线稿只画了轮廓和几根排线；如果模型给出的颜色在里面从艳粉渐变到淡粉，
亮度一点没变、色度变了一大片 —— 人眼立刻看出这是"滤镜上色"而不是"平涂"。

## 指标

`blotch`：只看**局部亮度很平**的像素（局部亮度标准差 < FLAT_STD），量它们的
**局部色度标准差**。这就是"平的地方颜色有多花"。

  blotch 高 = 同一块平涂里颜色在漂 → 廉价
  blotch 低 = 颜色是一块一块的 → 像人画的

⚠ 它和 `cTV` 的区别：`cTV` 把**边界**也算进去了，而边界上色度变化是**应该**的。
`blotch` 只统计亮度平坦处，边界被排除在外。

## 用法

    python tools/blotch_eval.py                # 只量现状
    python tools/blotch_eval.py --sweep        # 扫 (r, eps) 找更好的配置
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import colorize_quality_eval as Q  # noqa: E402
import fast_guided_check as F  # noqa: E402

GEN = os.path.join(HERE, "real_samples_gen")
PAGES = ["col_school", "col_street", "col_park", "bw_face", "bw_hatch"]
# 「局部亮度标准差低于这个值」就算平涂区。0.03 ≈ 亮度波动不到 8/255。
FLAT_STD = 0.03
# 统计 blotch 时的局部窗口半径（全分辨率）
STAT_R = 6


def local_std(a, r):
    """局部标准差（用 box_filter 算，O(N)）。"""
    m = Q.box_filter(a, r)
    m2 = Q.box_filter(a * a, r)
    return np.sqrt(np.maximum(m2 - m * m, 0.0))


def blotch_of(out_rgb, gray_full):
    """平涂区内的色度波动。返回 (blotch, 平涂区占比)。"""
    a = np.asarray(out_rgb, dtype=np.float32) / 255.0
    y, cb, cr = C.ycc(a)
    chroma = np.hypot(cb, cr)
    lum = Q.luma(gray_full) / 255.0
    flat = local_std(lum, STAT_R) < FLAT_STD
    if flat.sum() < 1000:
        return 0.0, 0.0
    cstd = local_std(chroma, STAT_R)
    return float(cstd[flat].mean()), float(flat.mean())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sweep", action="store_true", help="扫 (r, eps)")
    ap.add_argument("--cap", type=int, default=512)
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])

    # 缓存每页的推理结果，sweep 时不用重跑
    cache = {}
    for name in PAGES:
        p = os.path.join(GEN, name + ".png")
        gt = Image.open(p).convert("RGB")
        bw = Q.desaturate(gt)
        inp, (tw, th) = C.prep(bw.convert("L"), args.cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        y_full, cb_full, cr_full = Q.ycc_planes(bw, small, gt.size)
        guide_low = np.asarray(
            bw.convert("L").resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        _, cb_low, cr_low = C.ycc(np.asarray(small, np.float32))
        cache[name] = dict(gt=gt, bw=bw, y=y_full, cb=cb_full, cr=cr_full,
                           gl=guide_low, cbl=cb_low / 255.0, crl=cr_low / 255.0)

    def run(name, r, eps):
        d = cache[name]
        if r is None:
            # 0.13.47：双线性，无导向滤波，也无纸白保护
            return Q.recombine(d["y"], d["cb"], d["cr"])
        return Q.recombine(d["y"], *Q.paper_protect(
            d["y"],
            F.fast_guided(d["y"], d["cbl"], d["gl"], r, 0, eps),
            F.fast_guided(d["y"], d["crl"], d["gl"], r, 0, eps), lo=0.95))

    if not args.sweep:
        print("%-12s %8s %8s %9s %8s %8s" % (
            "页", "blotch", "平涂占比", "edgeAlign", "cTV", "meanC"))
        for name in PAGES:
            d = cache[name]
            rgb = run(name, F.R_FULL if False else 5, 1e-4)
            b, f = blotch_of(rgb, d["bw"])
            m = Q.metrics(rgb, d["bw"])
            print("%-12s %8.4f %7.1f%% %9.3f %8.3f %8.4f" % (
                name, b, 100 * f, m["edgeAlign"], m["cTV"], m["meanC"]))
        return

    # ---- 扫 (r, eps) ----
    cfgs = [(None, None)] + [(r, e) for r in (5, 9, 14, 20, 28)
                             for e in (1e-4, 1e-3, 1e-2, 4e-2)]
    print("%-14s %9s %9s %9s %9s %9s" % (
        "配置", "blotch", "edgeAlign", "cTV", "meanC", "corr"))
    base = {}
    for r, eps in cfgs:
        bs, es, cs, ms, cors = [], [], [], [], []
        for name in PAGES:
            d = cache[name]
            rgb = run(name, r, eps)
            b, _ = blotch_of(rgb, d["bw"])
            ref = np.hypot(*C.ycc(np.asarray(run(name, None, None), np.float32) / 255.0)[1:])
            m = Q.metrics(rgb, d["bw"], ref_chroma=ref)
            bs.append(b); es.append(m["edgeAlign"]); cs.append(m["cTV"])
            ms.append(m["meanC"]); cors.append(m["corr"])
        n = len(PAGES)
        label = "双线性(0.13.47)" if r is None else "r=%d eps=%.0e" % (r, eps)
        print("%-14s %9.4f %9.3f %9.3f %9.4f %9.3f" % (
            label, sum(bs) / n, sum(es) / n, sum(cs) / n, sum(ms) / n, sum(cors) / n))
        if r is None:
            base = dict(b=sum(bs) / n, e=sum(es) / n, m=sum(ms) / n)


if __name__ == "__main__":
    main()
