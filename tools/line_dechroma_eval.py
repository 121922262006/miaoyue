# -*- coding: utf-8 -*-
"""线条去色（局部对比度判据）的离线评估 —— 0.13.49。

## 这条改的是哪个问题

0.13.48 加了纸白保护以后，`bw_face` 上出现一个反效果：**皮肤被漂成纯白，
而模型涂在轮廓线上的肤色没被削掉** → 橙色线条成了脸上唯一的颜色。

暗部抑制（`k = smoothstep(0.06, 0.35, Y)`）拦不住它：它只看**绝对亮度**，
而漫画的草稿线/分格线/铅笔质感轮廓线大量落在 Y 100~180（中灰）。

判据换成**局部对比度**：

    detail = box_mean(lum, DET_R) - lum       # 正数 = 比邻域暗 = 线
    k_line = 1 - smoothstep(DET_LO, DET_HI, detail)

## 与 Kotlin 实现的对齐点（三处，都必须一致，否则数对不上）

1. 均值窗口是**方窗** `(2·DET_R+1)²`，边界**复制**（`Q.box_filter` 就是
   `np.pad(mode="edge")` + 固定除数），不是"窗口收缩、除数变小"；
2. `detail` 先**截断成整数**再查表（Kotlin 里是 `(mean - lum).toInt()`）；
3. 乘的位置在 `recombine` 的暗部抑制**之前**（乘法可交换，但别改成加法）。

## 用法

    python tools/line_dechroma_eval.py              # 只打印指标
    python tools/line_dechroma_eval.py --shots      # 额外生成对比图
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image, ImageDraw, ImageFont

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import colorize_quality_eval as Q  # noqa: E402
import fast_guided_check as F  # noqa: E402

GEN = os.path.join(HERE, "real_samples_gen")
SHOTS = os.path.join(HERE, "..", "docs", "screenshots")
PAGES = ["col_school", "col_street", "col_park", "bw_face", "bw_hatch"]

# 与 ChromaFilter 的常量一一对应
DET_R = 6
DET_LO = 20.0
DET_HI = 60.0
PAPER_LO = 0.95
GUIDE_R = 5
GUIDE_EPS = 1e-4


def line_scale(detail):
    """`1 - smoothstep(DET_LO, DET_HI, detail)`，与 ChromaFilter.lineScale 同。"""
    t = np.clip((detail - DET_LO) / (DET_HI - DET_LO), 0.0, 1.0)
    return 1.0 - t * t * (3.0 - 2.0 * t)


def line_k(lum):
    """亮度图 → 线条去色系数（0..1）。

    `lum` 是 0..255 口径。`np.trunc` 对应 Kotlin 的 `toInt()`（向零截断），
    负的 detail（比邻域亮）会被 clip 成 0 → 查表得 1，一点不削。
    """
    mean = Q.box_filter(lum, DET_R)
    d = np.clip(np.trunc(mean - lum), 0, 255)
    return line_scale(d)


def render(d, with_line):
    """跑一遍完整后处理：导向滤波 → 纸白保护 →（可选）线条去色 → YCbCr 重组。"""
    cb = F.fast_guided(d["y"], d["cbl"], d["gl"], GUIDE_R, 0, GUIDE_EPS)
    cr = F.fast_guided(d["y"], d["crl"], d["gl"], GUIDE_R, 0, GUIDE_EPS)
    cb, cr = Q.paper_protect(d["y"], cb, cr, lo=PAPER_LO)
    if with_line:
        k = line_k(Q.luma(d["bw"]))
        cb = cb * k
        cr = cr * k
    return Q.recombine(d["y"], cb, cr)


def load(sess, cap):
    cache = {}
    for name in PAGES:
        gt = Image.open(os.path.join(GEN, name + ".png")).convert("RGB")
        bw = Q.desaturate(gt)
        inp, (tw, th) = C.prep(bw.convert("L"), cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        y_full, cb_full, cr_full = Q.ycc_planes(bw, small, gt.size)
        guide_low = np.asarray(
            bw.convert("L").resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        _, cb_low, cr_low = C.ycc(np.asarray(small, np.float32))
        cache[name] = dict(gt=gt, bw=bw, y=y_full, cb=cb_full, cr=cr_full,
                           gl=guide_low, cbl=cb_low / 255.0, crl=cr_low / 255.0,
                           small=small)
    return cache


# ───────────────────────── 对比图 ─────────────────────────

def _font(size):
    for p in (r"C:\Windows\Fonts\msyh.ttc", r"C:\Windows\Fonts\simhei.ttf"):
        if os.path.exists(p):
            return ImageFont.truetype(p, size)
    return ImageFont.load_default()


def figure_face(cache, out_path):
    """bw_face：整页 + 下巴/手放大，三列 = 原图 / 0.13.48 / 0.13.49。"""
    d = cache["bw_face"]
    a = Image.fromarray(render(d, False))
    b = Image.fromarray(render(d, True))
    orig = d["gt"]

    cell = 520
    w0, h0 = orig.size
    full_h = int(h0 * cell / w0)
    # 放大区：下巴轮廓 + 手指/手背轮廓（这两处最刺眼 —— 原来是一圈橙褐色的线）
    crop = (395, 915, 655, 1115)
    cw, ch = crop[2] - crop[0], crop[3] - crop[1]
    zoom_h = int(ch * cell / cw)

    pad, top, label_h = 14, 46, 34
    W = pad + 3 * (cell + pad)
    H = top + full_h + label_h + zoom_h + label_h + pad
    canvas = Image.new("RGB", (W, H), (24, 24, 26))
    dr = ImageDraw.Draw(canvas)
    f = _font(26)
    fs = _font(22)

    heads = ["原图（黑白）", "0.13.48 现状", "0.13.49 线条去色"]
    for i, h in enumerate(heads):
        dr.text((pad + i * (cell + pad) + 6, 10), h, fill=(235, 235, 235), font=f)

    for i, img in enumerate([orig, a, b]):
        x = pad + i * (cell + pad)
        canvas.paste(img.resize((cell, full_h), Image.LANCZOS), (x, top))
        z = img.crop(crop).resize((cell, zoom_h), Image.LANCZOS)
        canvas.paste(z, (x, top + full_h + label_h))

    dr.text((pad + 4, top + full_h + 4), "整页", fill=(170, 170, 170), font=fs)
    dr.text((pad + 4, top + full_h + label_h + zoom_h + 4),
            "下巴轮廓 + 手（放大 %.1f 倍）" % (cell / cw), fill=(170, 170, 170), font=fs)
    canvas.save(out_path, quality=88, optimize=True)
    print("写入", out_path, canvas.size)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--shots", action="store_true", help="生成 docs/screenshots 下的对比图")
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
    cache = load(sess, args.cap)

    print("%-12s %8s %8s %9s %8s %8s" % (
        "页", "bleed", "edgeAlign", "meanC", "corr", "paper"))
    agg = {}
    for tag, wl in (("A 不去色", False), ("C 线条去色", True)):
        rows = []
        for name in PAGES:
            d = cache[name]
            rgb = render(d, wl)
            ref = np.hypot(*C.ycc(np.asarray(render(d, False), np.float32) / 255.0)[1:])
            m = Q.metrics(rgb, d["bw"], ref_chroma=ref)
            rows.append(m)
            print("%-12s %8.4f %8.3f %9.4f %8.3f %8.4f" % (
                name, m["bleed"], m["edgeAlign"], m["meanC"], m["corr"], m["paper"]))
        n = len(PAGES)
        agg[tag] = {k: sum(r[k] for r in rows) / n for k in rows[0]}
        print("%-12s %8.4f %8.3f %9.4f %8.3f %8.4f" % (
            "→ 平均", agg[tag]["bleed"], agg[tag]["edgeAlign"], agg[tag]["meanC"],
            agg[tag]["corr"], agg[tag]["paper"]))
        print()

    a, c = agg["A 不去色"], agg["C 线条去色"]
    print("bleed 改善 %.2f 倍；meanC %+.1f%%；edgeAlign %+.3f" % (
        a["bleed"] / c["bleed"], 100 * (c["meanC"] / a["meanC"] - 1),
        c["edgeAlign"] - a["edgeAlign"]))

    if args.shots:
        os.makedirs(SHOTS, exist_ok=True)
        figure_face(cache, os.path.join(SHOTS, "AI上色-线条去色-0.13.49.jpg"))


if __name__ == "__main__":
    main()
