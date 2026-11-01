# -*- coding: utf-8 -*-
"""AI 上色「廉价感」的定量 + 视觉评估台。

## 问题

用户反馈上色"质量差 / 廉价"。上一轮（0.13.46）修掉的是**线稿糊**（整张缩放 → 保亮度重组），
但真机结果里还有三个明显毛病：

  1. **颜色边界不跟线条走** —— 色度是 512 的推理结果双线性放大 3~4 倍，
     边界是"云状"的，而线稿是锐的 → 一看就是滤镜。
  2. **同色区域有色斑** —— 一块肌肉上黄一块粉一块。
  3. **纸白被染色** —— 对话框变成奶黄色。

## 本脚本做什么

1. 用**带真值的样本**（ComfyUI 造的全彩页，褪成黑白当输入、原彩图当基准）跑模型；
2. 对同一个推理结果套不同的**后处理**，横向比较；
3. 出指标 + 出放大对比图。

## 指标（都不依赖"颜色猜得对不对"，只量质感）

  edgeAlign  色度梯度与亮度梯度的相关系数。**越高 = 颜色边界越贴合线稿**（核心指标）
  cTV        色度总变差（归一化）。越低越平滑、色斑越少；但过低意味着糊
  bleed      Y<70（线条/暗部）像素上的平均彩度。越低越好
  paper      Y>235（纸白）像素上的平均彩度。越低越好

用法：
    python tools/colorize_quality_eval.py --cap 512
    python tools/colorize_quality_eval.py --only col_school
"""
import argparse
import glob
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402

GEN = os.path.join(HERE, "real_samples_gen")
OUT_DIR = os.path.join(HERE, "colorize_out")

# 带真值的样本：ComfyUI 造的全彩页。褪成黑白当输入，原彩图当基准。
GT_PAGES = ["col_school", "col_street", "col_park"]


# ───────────────────────── 基础工具 ─────────────────────────

def luma(rgb):
    a = np.asarray(rgb, dtype=np.float32)
    return 0.299 * a[:, :, 0] + 0.587 * a[:, :, 1] + 0.114 * a[:, :, 2]


def desaturate(im):
    """全彩 → 黑白（保留亮度）。模拟"这页本来是黑白的"。"""
    return Image.fromarray(luma(im).astype(np.uint8), "L").convert("RGB")


def box_filter(a, r):
    """半径 r 的均值滤波（可分离 + 累加和），O(N)。a: (H,W) float32。"""
    if r <= 0:
        return a
    k = 2 * r + 1
    # 先横向
    pad = np.pad(a, ((0, 0), (r + 1, r)), mode="edge")
    cs = np.cumsum(pad, axis=1, dtype=np.float64)
    a = ((cs[:, k:] - cs[:, :-k]) / k).astype(np.float32)
    # 再纵向
    pad = np.pad(a, ((r + 1, r), (0, 0)), mode="edge")
    cs = np.cumsum(pad, axis=0, dtype=np.float64)
    a = ((cs[k:, :] - cs[:-k, :]) / k).astype(np.float32)
    return a


def guided_filter(guide, src, r, eps):
    """He et al. 导向滤波。guide/src 同尺寸 (H,W) float32，返回 q。

    q = meanA*guide + meanB —— 在 guide 平坦处 q≈src 的局部均值（平滑），
    在 guide 有边缘处 a 大、b 小，q 跟着 guide 走（边缘吸附）。
    """
    mI = box_filter(guide, r)
    mP = box_filter(src, r)
    corrI = box_filter(guide * guide, r)
    corrIP = box_filter(guide * src, r)
    varI = corrI - mI * mI
    covIP = corrIP - mI * mP
    a = covIP / (varI + eps)
    b = mP - a * mI
    return box_filter(a, r) * guide + box_filter(b, r)


# ───────────────────────── 色度重组的各种后处理 ─────────────────────────

def ycc_planes(gray_full, col_small, size):
    """把上色小图拆成 (Y_full, Cb_full, Cr_full)。

    ★ Cb/Cr 要**先 +128 转成无符号**再送进 PIL 放大 —— 它们本来就是 -128..127，
      直接当灰度图会被截断成 0，色度全丢（这个坑在 0.13.46 的 Python 对照里踩过一次）。
      返回值统一归一化到 ±0.5，与 recombine 里的 y(0..1) 同一量纲。
    """
    rgb = np.asarray(col_small, dtype=np.float32)          # 0..255
    _, cb, cr = C.ycc(rgb)                                 # cb/cr: -128..127
    cb_img = Image.fromarray(np.clip(cb + 128, 0, 255).astype(np.uint8), "L")
    cr_img = Image.fromarray(np.clip(cr + 128, 0, 255).astype(np.uint8), "L")
    cb_f = (np.asarray(cb_img.resize(size, Image.BILINEAR), dtype=np.float32) - 128.0) / 255.0
    cr_f = (np.asarray(cr_img.resize(size, Image.BILINEAR), dtype=np.float32) - 128.0) / 255.0
    y_full = luma(gray_full) / 255.0
    return y_full, cb_f, cr_f


def recombine(y, cb, cr, guard_lo=0.06, guard_hi=0.35, sat=1.0):
    """YCbCr 重组 + 暗部抑制 + 可选饱和增益。返回 uint8 RGB。"""
    t = np.clip((y - guard_lo) / (guard_hi - guard_lo), 0, 1)
    k = t * t * (3 - 2 * t)
    cb = cb * k * sat
    cr = cr * k * sat
    r = y + 1.402 * cr
    g = y - 0.344136 * cb - 0.714136 * cr
    b = y + 1.772 * cb
    out = np.stack([r, g, b], axis=2) * 255.0
    return np.clip(out, 0, 255).astype(np.uint8)


def paper_protect(y, cb, cr, lo=0.93, hi=1.0):
    """纸白保护：亮度接近纯白的像素按比例收掉色度。

    模型会在对话框/白纸上涂一层奶黄，非常显眼。真实的漫画上色里纸就是白的
    （只有极少数场景故意留色），所以这一条几乎不会有副作用。
    """
    t = np.clip((y - lo) / (hi - lo), 0, 1)
    k = 1.0 - t * t * (3 - 2 * t)
    return cb * k, cr * k


# ───────────────────────── 指标 ─────────────────────────

def grad_mag(a):
    """|dy| + |dx|，两边都裁成 (H-1, W-1) —— 否则两个梯度的形状差一行一列，加不起来。"""
    gy = np.abs(np.diff(a, axis=0))[:, :-1]     # (H-1, W) -> (H-1, W-1)
    gx = np.abs(np.diff(a, axis=1))[:-1, :]     # (H, W-1) -> (H-1, W-1)
    return gy + gx


def metrics(out_rgb, gray_full, ref_chroma=None):
    """质量指标。

    @param ref_chroma 参照色度图（0..0.5 口径，来自未滤波的模型输出）。
        给了就额外算两个**防退化**指标 —— 见下。

    ## 为什么需要防退化指标

    `edgeAlign` 是可以被"作弊"的：把色度做成 `a·亮度 + b`（a 全局常数），
    色度梯度就和亮度梯度完全同相，edgeAlign 冲到 1.0，但颜色全是错的。
    所以只看 edgeAlign 会一路把滤波半径往大调。

    `meanC` 整页平均彩度：色被洗掉时它会掉。
    `corr` 与未滤波色度的相关系数：色被"重画"成另一套时它会掉。
    """
    a = np.asarray(out_rgb, dtype=np.float32) / 255.0
    y, cb, cr = C.ycc(a)
    chroma = np.hypot(cb, cr)
    gl = grad_mag(luma(gray_full) / 255.0)
    gc = grad_mag(chroma)
    # 相关系数（两个都裁成同尺寸）
    gl = gl[:gc.shape[0], :gc.shape[1]].ravel()
    gc = gc.ravel()
    if gl.std() < 1e-6 or gc.std() < 1e-6:
        align = 0.0
    else:
        align = float(np.corrcoef(gl, gc)[0, 1])
    # 色度总变差（按像素数归一）
    tv = float(gc.mean())
    lum_full = luma(gray_full)
    dark = lum_full < 70
    bright = lum_full > 235
    bleed = float(chroma[dark].mean()) if dark.any() else 0.0
    paper = float(chroma[bright].mean()) if bright.any() else 0.0
    out = dict(edgeAlign=align, cTV=tv, bleed=bleed, paper=paper, meanC=float(chroma.mean()))
    if ref_chroma is not None:
        x = chroma.ravel()
        r = ref_chroma.ravel()
        out["corr"] = float(np.corrcoef(x, r)[0, 1]) if x.std() > 1e-9 and r.std() > 1e-9 else 0.0
    return out


# ───────────────────────── 主流程 ─────────────────────────

VARIANTS = [
    # (名字, 后处理函数)
    ("V0 现状(双线性)", lambda y, cb, cr: recombine(y, cb, cr)),
    ("V1 导向 r=6", lambda y, cb, cr: recombine(
        y, guided_filter(y, cb, 6, 1e-4), guided_filter(y, cr, 6, 1e-4))),
    ("V2 导向 r=12", lambda y, cb, cr: recombine(
        y, guided_filter(y, cb, 12, 1e-4), guided_filter(y, cr, 12, 1e-4))),
    ("V3 导向 r=12 + 纸白", lambda y, cb, cr: recombine(
        y, *paper_protect(y, guided_filter(y, cb, 12, 1e-4), guided_filter(y, cr, 12, 1e-4)))),
    ("V4 导向 r=12 + 纸白 + 饱和1.15", lambda y, cb, cr: recombine(
        y, *paper_protect(y, guided_filter(y, cb, 12, 1e-4), guided_filter(y, cr, 12, 1e-4)),
        sat=1.15)),
]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--only", default="")
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])

    os.makedirs(OUT_DIR, exist_ok=True)
    pages = [p for p in GT_PAGES if args.only in p]
    agg = {name: [] for name, _ in VARIANTS}

    for name in pages:
        gt = Image.open(os.path.join(GEN, name + ".png")).convert("RGB")
        bw = desaturate(gt)
        inp, (tw, th) = C.prep(bw.convert("L"), args.cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        y, cb, cr = ycc_planes(bw, small, gt.size)
        print("\n=== %s  %dx%d  推理 %dx%d ===" % (name, gt.width, gt.height, tw, th))
        print("%-30s %9s %7s %7s %7s" % ("变体", "edgeAlign", "cTV", "bleed", "paper"))
        outs = []
        for vname, fn in VARIANTS:
            rgb = fn(y, cb, cr)
            m = metrics(rgb, bw)
            for k in m:
                agg[vname].append(m[k])
            print("%-30s %9.3f %7.2f %7.2f %7.2f" % (
                vname, m["edgeAlign"], m["cTV"], m["bleed"], m["paper"]))
            outs.append((vname, Image.fromarray(rgb, "RGB")))

        # 视觉：原彩图 / 现状 / 最好的变体，同一块区域放大 3 倍
        box = C.pick_crop(bw.convert("L"), 190, 150)
        tiles = [("真值(原彩图)", gt)] + outs
        save_montage(tiles, box, 3.0, os.path.join(OUT_DIR, "q_%s.png" % name))

    print("\n=== 汇总（%d 页平均）===" % len(pages))
    print("%-30s %9s %7s %7s %7s" % ("变体", "edgeAlign", "cTV", "bleed", "paper"))
    for vname, _ in VARIANTS:
        v = agg[vname]
        n = len(pages)
        print("%-30s %9.3f %7.2f %7.2f %7.2f" % (
            vname, sum(v[0::4]) / n, sum(v[1::4]) / n, sum(v[2::4]) / n, sum(v[3::4]) / n))


def save_montage(tiles, box, zoom, path):
    x0, y0, x1, y1 = box
    tw, th = int((x1 - x0) * zoom), int((y1 - y0) * zoom)
    cols = len(tiles)
    canvas = Image.new("RGB", (tw * cols + 10 * (cols - 1), th + 24), "white")
    d = ImageDraw.Draw(canvas)
    for i, (label, img) in enumerate(tiles):
        d.text((i * (tw + 10) + 3, 6), label, fill=(0, 0, 0))
        canvas.paste(img.convert("RGB").crop(box).resize((tw, th), Image.NEAREST),
                     (i * (tw + 10), 22))
    canvas.save(path)
    print("  → %s %s" % (path, canvas.size))


if __name__ == "__main__":
    main()
