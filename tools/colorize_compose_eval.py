# -*- coding: utf-8 -*-
"""AI 上色 · 第 2 步「贴回方式」对比（对应 ColorizeBackend.composeKeepLuma）。

## 为什么要单独评估贴回

模型在 512 长边上推理，结果必须放大回全页。原来的做法是
`drawBitmap(colored, null, rect, FILTER)` —— **整张 RGB 双线性放大**。
线稿是高频，一放大就糊成灰边、小字发虚、色块边缘溢到白纸上。

改成「亮度取原图、色度取模型」（YCbCr 重组）能免费拿回全分辨率，但它有
两个**副作用**必须先量清楚，否则会把"线糊"换成"线被染色"：

1. **暗部的彩边**：YCbCr 重组里 `R = Y + 1.402·Cr`，Y 很小时色度仍然照加 ——
   黑线（Y≈20）旁边若有强色块，双线性上采样渗过来的 Cr 会把线染成暗红。
2. **饱和度失真**：丢掉模型自己的亮度后，模型"靠压暗来加深颜色"的色块会变粉。

本工具输出：
  · `cmp_<name>.png`  —— 原图 / A整张缩放 / B保亮度 / C保亮度+暗部抑制 四栏（局部放大）
  · `stat_<name>.json` —— 上面那些副作用的量化值（暗部平均彩度、模型亮度偏差）

用法:
  python tools/colorize_compose_eval.py                # hr_03 + hr_05
  python tools/colorize_compose_eval.py --cap 512 --only hr_05
"""
import argparse
import glob
import json
import os
import time

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")
SAMPLES = os.path.join(HERE, "real_samples")
OUT_DIR = os.path.join(HERE, "colorize_out")


def _round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def prep(gray_img, cap):
    """与 colorize_eval.prep 完全同口径（ColorizeBackend.enhance 也是这一套）。"""
    w, h = gray_img.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = _round32(w * s), _round32(h * s)
    g = np.asarray(gray_img.resize((tw, th), Image.LANCZOS), dtype=np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), dtype=np.float32)
    inp[0, 0] = g
    return inp, (tw, th)


# ----------------------------------------------------------------------
#  贴回：三种做法
# ----------------------------------------------------------------------
def ycc(rgb):
    """rgb: float32 HxWx3（0..255）-> (Y, Cb-128, Cr-128)，与 Kotlin 端同一组系数。"""
    r, g, b = rgb[..., 0], rgb[..., 1], rgb[..., 2]
    y = 0.299 * r + 0.587 * g + 0.114 * b
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return y, cb, cr


def from_ycc(y, cb, cr):
    r = y + 1.402 * cr
    g = y - 0.344136 * cb - 0.714136 * cr
    b = y + 1.772 * cb
    return np.clip(np.stack([r, g, b], axis=2), 0, 255)


def up(arr, size, resample):
    """把单通道 float 数组放大到 size（PIL 的 'F' 模式做浮点重采样）。"""
    im = Image.fromarray(arr.astype(np.float32), mode="F")
    return np.asarray(im.resize(size, resample), dtype=np.float32)


def compose_a_rgb_scale(gray_full, col_small):
    """A：现状 —— 整张 RGB 双线性放大（= 旧的 drawBitmap 缩放）。"""
    return np.asarray(
        col_small.resize(gray_full.size, Image.BILINEAR), dtype=np.float32)


def compose_b_keep_luma(gray_full, col_small, chroma_resample=Image.BILINEAR):
    """B：保亮度 —— Y 取原图全分辨率，Cb/Cr 取模型再放大。"""
    _, cb, cr = ycc(np.asarray(col_small, dtype=np.float32))
    cb = up(cb, gray_full.size, chroma_resample)
    cr = up(cr, gray_full.size, chroma_resample)
    y = np.asarray(gray_full, dtype=np.float32)
    return from_ycc(y, cb, cr)


def compose_c_keep_luma_dark_guard(gray_full, col_small, lo=0.06, hi=0.35,
                                   chroma_resample=Image.BILINEAR, gain=1.0):
    """C：保亮度 + 暗部抑制 —— Y 越暗，色度乘的系数越小（保住黑线）。

    `k = smoothstep(lo, hi, Y/255)`：Y < lo*255 处几乎完全不加色（黑线仍是黑线），
    Y > hi*255 处全额加色。gain 是整体饱和增益（模型色度偏淡时补一点）。
    """
    _, cb, cr = ycc(np.asarray(col_small, dtype=np.float32))
    cb = up(cb, gray_full.size, chroma_resample)
    cr = up(cr, gray_full.size, chroma_resample)
    y = np.asarray(gray_full, dtype=np.float32)
    t = np.clip((y / 255.0 - lo) / max(1e-6, hi - lo), 0.0, 1.0)
    k = t * t * (3.0 - 2.0 * t)                    # smoothstep
    return from_ycc(y, cb * k * gain, cr * k * gain)


# ----------------------------------------------------------------------
#  统计：把"副作用"变成数字
# ----------------------------------------------------------------------
def stats_of(name, gray_full, model_rgb_small, variants):
    y_full = np.asarray(gray_full, dtype=np.float32)
    _, cb_m, cr_m = ycc(np.asarray(model_rgb_small, dtype=np.float32))
    chroma_m = np.hypot(cb_m, cr_m)

    # 模型自己输出的亮度 vs 输入亮度：差得越多，丢掉它越"失真"
    y_model_small = ycc(np.asarray(model_rgb_small, dtype=np.float32))[0]
    y_model = up(y_model_small, gray_full.size, Image.BILINEAR)
    d_luma = float(np.mean(np.abs(y_model - y_full)))

    # 暗部（线稿）与亮部（纸白）分别看彩度
    dark = y_full < 70
    bright = y_full > 235
    rows = {
        "file": name,
        "size": list(gray_full.size),
        "model_chroma_mean": float(np.mean(chroma_m)),
        "luma_delta_model_vs_src": d_luma,
        "dark_frac": float(dark.mean()),
        "bright_frac": float(bright.mean()),
    }
    for label, rgb in variants.items():
        _, cb, cr = ycc(rgb)
        ch = np.hypot(cb, cr)
        rows[label] = {
            "chroma_mean": float(ch.mean()),
            # ★ 关键指标：黑线上被染了多少色（越小越好，0 = 线保持纯黑）
            "chroma_on_dark": float(ch[dark].mean()) if dark.any() else 0.0,
            "chroma_on_bright": float(ch[bright].mean()) if bright.any() else 0.0,
            # 线稿锐度：梯度幅值均值（越大越锐）
            "edge": float(np.mean(np.abs(np.diff(y_full, axis=0)))),
        }
    return rows


def crop_zoom(imgs, box, zoom, labels):
    """imgs: [PIL] 同一区域裁出来并放大，横排成一张图。"""
    tiles = []
    for im in imgs:
        t = im.convert("RGB").crop(box)
        t = t.resize((int(t.width * zoom), int(t.height * zoom)), Image.NEAREST)
        tiles.append(t)
    w = tiles[0].width
    h = tiles[0].height
    canvas = Image.new("RGB", (w * len(tiles) + 8 * (len(tiles) - 1), h + 20), "white")
    d = ImageDraw.Draw(canvas)
    for i, t in enumerate(tiles):
        canvas.paste(t, (i * (w + 8), 20))
        d.text((i * (w + 8) + 4, 5), labels[i], fill=(0, 0, 0))
    return canvas


def pick_crop(gray_full, w=220, h=170):
    """挑一块"线稿密集"的区域：按 40x40 块的梯度能量取最大。"""
    a = np.asarray(gray_full, dtype=np.float32)
    gy = np.abs(np.diff(a, axis=0))                # (H-1, W)
    gx = np.abs(np.diff(a, axis=1))                # (H, W-1)
    g = gy[:, :-1] + gx[:-1, :]                    # 都裁成 (H-1, W-1)
    # 积分图太麻烦，直接分块求和
    bs = 40
    hh, ww = (g.shape[0] // bs) * bs, (g.shape[1] // bs) * bs
    blocks = g[:hh, :ww].reshape(hh // bs, bs, ww // bs, bs).sum(axis=(1, 3))
    # 排除最外圈（白边/页码）
    m = 1
    inner = blocks[m:-m, m:-m]
    iy, ix = np.unravel_index(np.argmax(inner), inner.shape)
    cy, cx = (iy + m) * bs + bs // 2, (ix + m) * bs + bs // 2
    x0 = int(np.clip(cx - w // 2, 0, max(0, a.shape[1] - w)))
    y0 = int(np.clip(cy - h // 2, 0, max(0, a.shape[0] - h)))
    return (x0, y0, x0 + w, y0 + h)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cap", type=int, default=512, help="推理长边（与手机端 CAP 一致）")
    ap.add_argument("--only", default="", help="只跑文件名含该串的图")
    ap.add_argument("--zoom", type=float, default=3.0)
    ap.add_argument("--dir", default="real_samples",
                    help="样本目录（相对 tools/）：real_samples 或 real_samples_gen")
    ap.add_argument("--glob", default="", help="文件名通配（默认 hr_*；gen 目录默认 *）")
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

    sample_dir = os.path.join(HERE, args.dir)
    pat = args.glob or ("hr_*" if args.dir == "real_samples" else "*")
    files = sorted(f for f in glob.glob(os.path.join(sample_dir, pat))
                   if f.lower().endswith((".jpg", ".jpeg", ".png", ".webp")))
    if args.only:
        files = [f for f in files if args.only in os.path.basename(f)]
    os.makedirs(OUT_DIR, exist_ok=True)

    all_stats = []
    for f in files:
        im = Image.open(f).convert("RGB")
        gray = im.convert("L")
        # 只取真黑白页（彩页在这里没意义：它们本该被跳过）
        arr = np.asarray(im, dtype=np.float32)
        sat = float(np.mean(arr.max(axis=2) - arr.min(axis=2)))
        if sat > 12:
            print("跳过彩页 %s（彩度 %.1f）" % (os.path.basename(f), sat))
            continue

        inp, (tw, th) = prep(gray, args.cap)
        t0 = time.time()
        out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        dt = time.time() - t0
        small = Image.fromarray(
            (np.clip(out[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")

        va = compose_a_rgb_scale(gray, small)
        vb = compose_b_keep_luma(gray, small)
        vc = compose_c_keep_luma_dark_guard(gray, small)

        name = os.path.splitext(os.path.basename(f))[0]
        st = stats_of(name, gray, small, {"A": va, "B": vb, "C": vc})
        st["cap"] = args.cap
        st["infer_size"] = [tw, th]
        st["seconds"] = round(dt, 2)
        all_stats.append(st)
        print("%-8s %s 推理 %dx%d %.2fs | 模型彩度 %.1f 亮度偏差 %.1f"
              % (name, "%dx%d" % im.size, tw, th, dt,
                 st["model_chroma_mean"], st["luma_delta_model_vs_src"]))
        for k in ("A", "B", "C"):
            s = st[k]
            print("   %s 彩度 %5.1f | 黑线上彩度 %5.1f | 纸上彩度 %5.1f"
                  % (k, s["chroma_mean"], s["chroma_on_dark"], s["chroma_on_bright"]))

        box = pick_crop(gray)
        png = crop_zoom(
            [im, Image.fromarray(va.astype(np.uint8)), Image.fromarray(vb.astype(np.uint8)),
             Image.fromarray(vc.astype(np.uint8))],
            box, args.zoom,
            ["original (BW)", "A: RGB scale", "B: keep luma", "C: keep luma+dark guard"])
        png.save(os.path.join(OUT_DIR, "cmp_%s.png" % name))
        print("   -> %s" % os.path.join(OUT_DIR, "cmp_%s.png" % name))

    with open(os.path.join(OUT_DIR, "compose_stats.json"), "w", encoding="utf-8") as fp:
        json.dump(all_stats, fp, ensure_ascii=False, indent=2)


if __name__ == "__main__":
    main()
