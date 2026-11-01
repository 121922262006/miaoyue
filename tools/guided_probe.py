#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""验证 `ChromaFilter` 导向滤波是不是「真机配色跑偏」的原因。

## 为什么要这个工具（`docs/评估-20261031-AI上色可用性.md` §17.5）

同一个 md5 的模型、同一页、同一个 352×512，PC 与真机的配色**完全不同**：

| | 高彩主峰 | 视觉 |
|---|---|---|
| PC（`tools/*.py`） | 131° | 橙发、暖肤、米黄/粉衣褶 |
| 真机（release 预览截图） | 302° / 338° | 淡蓝发、**蓝紫皮肤**、蓝格裙 |

已经逐条排除：裁白边、自动色阶、双重缩放、模型文件 md5、ORT 优化级别。
剩下唯一没验过的差异是 `composeKeepLuma` 里的 **`ChromaFilter` 导向滤波** ——
PC 端所有工具（`color_gap.compose_keep_luma`）都**没有**这一步。

## 为什么导向滤波*可能*真的会转色相

`coeffs()` 对 Cb、Cr **各自独立**拟合 `q = a·I + b`，两通道的 `a`、`b` 不同。
于是 `(Cb, Cr)` 这个二维向量被两个不同的仿射变换作用 —— 方向和模长都会变。
在「色度与亮度弱相关」的大面积平涂区（皮肤最典型），`a≈0`、`q≈mean(P)`，
这一步是恒等；但在**高反差区**（线稿、网点、明暗交界），`a` 可以很大，
`q` 就变成 `p` 的一次函数再外推，**可以越过零点**（= 色相转 180°）。

## 口径：逐步复刻 `ColorizeBackend.enhance` + `composeKeepLuma`

1. `toGray` → 缩到 32 倍数、长边 ≤512（**双线性**，与 `createScaledBitmap(...,true)` 同）
2. `grayPixels`：`0.299R+0.587G+0.114B` / 255
3. `autoLevels`：1%/99% 分位拉伸
4. 张量 `[1,5,H,W]`，ch0=灰度，ch1..4 = 0
5. 推理 → `[1,3,H,W]` → `buildBitmap`（clamp + 四舍五入到 8 位）
6. `cbLow/crLow`：从 **8 位 RGB** 取 BT.601 色度，`/255` 归一到 ±0.5
7. `guide`：**原页**按 `(j+0.5)*rh/chh` / `(i+0.5)*rw/cw` **最近邻**取样，`lumOf/255`
8. `ChromaFilter.coeffs(guide, cbLow, R=5, EPS=1e-4)`，Cb/Cr 各一遍
9. 逐像素：`q = a↑·(lum/255) + b↑`（双线性上采样 `a`、`b`）
10. `k = GUARD[lum] × PAPER_K[lum] × LINE_K[局部均值 − lum]`
11. `R = Y + 1.402·cr·k`、`G = Y − 0.344136·cb·k − 0.714136·cr·k`、`B = Y + 1.772·cb·k`

`PaperMask` 不实现：它是「纯白页专用」的空间掩膜，真扫描页返回 null，
这一页（`p20.jpg`）走的是 `PAPER_K` 查表那条分支。

## 输出的四组对照（这就是判据）

| 组 | 含义 |
|---|---|
| `A_bilinear` | 纯双线性、无滤波无抑制 —— 等于 PC 端 `color_gap.compose_keep_luma` 的口径 |
| `B_guided` | 只加导向滤波，不加任何抑制 |
| `C_full` | 完整 App 口径（导向滤波 + 三重抑制） |
| `D_nofilter_full` | 只加三重抑制、**不**加导向滤波（用来分离"抑制"与"滤波"各自的贡献） |

如果 `B_guided` 的主峰从 `A` 的 131° 变成 ~302°/338°，**证实**；
如果四个都在 130° 附近，导向滤波被**排除**，嫌疑转到抑制表或 PaperMask。

用法:
  python tools/guided_probe.py --page p20.jpg --out <dir>
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")

# ---- 与 ColorizeBackend 常量一一对应 -------------------------------------
CAP = 512
GUARD_LO, GUARD_HI = 0.06, 0.35
PAPER_LO = 0.95
DET_R = 6
DET_LO, DET_HI = 20.0, 60.0
CF_R = 5
CF_EPS = 1e-4


# ---- 纯函数（与 Kotlin 逐行对应） ----------------------------------------

def round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def target_size(w, h, cap=CAP):
    """`ColorizeBackend.targetSize`。"""
    s = min(1.0, cap / float(max(w, h)))
    return round32(w * s), round32(h * s)


def auto_levels(g):
    """`ColorizeBackend.autoLevels`：1%/99% 分位拉伸，原地。"""
    if g.size == 0:
        return g
    idx = np.clip((g * 255.0).astype(np.int32), 0, 255)
    hist = np.bincount(idx.ravel(), minlength=256)
    n = g.size
    lo_target = int(n * 0.01)
    hi_target = int(n * 0.99)
    lo = 0
    acc = 0
    while lo < 255 and acc < lo_target:
        acc += hist[lo]
        lo += 1
    hi = 255
    acc = 0
    while hi > 0 and acc < (n - hi_target):
        acc += hist[hi]
        hi -= 1
    lo_v = lo / 255.0
    hi_v = hi / 255.0
    if hi_v - lo_v < 0.05:
        return g
    scale = 1.0 / (hi_v - lo_v)
    return np.clip((g - lo_v) * scale, 0.0, 1.0)


def smoothstep(lo, hi, x):
    t = np.clip((x - lo) / (hi - lo), 0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)


def guard_table():
    i = np.arange(256, dtype=np.float64)
    return smoothstep(GUARD_LO, GUARD_HI, i / 255.0).astype(np.float32)


def paper_table():
    i = np.arange(256, dtype=np.float64)
    return (1.0 - smoothstep(PAPER_LO, 1.0, i / 255.0)).astype(np.float32)


def line_table():
    """`ChromaFilter.lineScale(detail) = 1 - smoothstep(20, 60, detail)`。"""
    i = np.arange(256, dtype=np.float64)
    return (1.0 - smoothstep(DET_LO, DET_HI, i)).astype(np.float32)


def box_filter(src, r):
    """半径 r 的方窗均值，边界复制（clamp-to-edge），O(N) 积分图。

    与 `ChromaFilter.boxFilter` 的 `np.pad(mode="edge")` 口径一致。
    """
    if r <= 0:
        return src.astype(np.float32, copy=True)
    h, w = src.shape
    k = 2 * r + 1
    p = np.pad(src.astype(np.float64), ((r, r), (r, r)), mode="edge")
    ii = np.zeros((p.shape[0] + 1, p.shape[1] + 1), np.float64)
    ii[1:, 1:] = p.cumsum(0).cumsum(1)
    s = ii[k:, k:] - ii[:-k, k:] - ii[k:, :-k] + ii[:-k, :-k]
    return (s / (k * k)).astype(np.float32)


def coeffs(guide, p, r, eps):
    """`ChromaFilter.coeffs`：返回 (a, b)，使 q ≈ a·guide + b。"""
    m_i = box_filter(guide, r)
    m_p = box_filter(p, r)
    corr_i = box_filter(guide * guide, r)
    corr_ip = box_filter(guide * p, r)
    var_i = corr_i - m_i * m_i
    cov_ip = corr_ip - m_i * m_p
    a = cov_ip / (var_i + eps)
    b = m_p - a * m_i
    a = box_filter(a, r)
    b = box_filter(b, r)
    return a.astype(np.float32), b.astype(np.float32)


def upsample_bilinear(low, ow, oh):
    """中心对齐双线性（与 `composeKeepLuma` ④ 的 `(i+0.5)*cw/rw-0.5` 同）。"""
    ch, cw = low.shape
    u = (np.arange(ow) + 0.5) * cw / ow - 0.5
    v = (np.arange(oh) + 0.5) * ch / oh - 0.5
    u = np.clip(u, 0.0, cw - 1.0)
    v = np.clip(v, 0.0, ch - 1.0)
    i0 = np.floor(u).astype(np.int32)
    j0 = np.floor(v).astype(np.int32)
    i1 = np.minimum(i0 + 1, cw - 1)
    j1 = np.minimum(j0 + 1, ch - 1)
    fx = (u - i0)[None, :]
    fy = (v - j0)[:, None]
    top = low[j0][:, i0] * (1 - fx) + low[j0][:, i1] * fx
    bot = low[j1][:, i0] * (1 - fx) + low[j1][:, i1] * fx
    return (top * (1 - fy) + bot * fy).astype(np.float32)


def ycc_from_u8(rgb_u8):
    """8 位 RGB → (Y 0..255, Cb, Cr 都是 ±0.5 归一化口径)。与 App 的 ① 同。"""
    a = rgb_u8.astype(np.float64) / 255.0
    r, g, b = a[..., 0], a[..., 1], a[..., 2]
    y = (0.299 * r + 0.587 * g + 0.114 * b) * 255.0
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return y, cb, cr


# ---- 统计（判据） --------------------------------------------------------

def hue_stats(rgb_u8, y_min=40, y_max=250, hi_lo=0.10):
    """彩度加权色相统计。口径与 `tools/hue_ref.py` 一致：
    `Cb+ = 0°(蓝)、Cr+ = 90°(红)、Cb− = 180°(黄)、Cr− = 270°(青)`。"""
    y, cb, cr = ycc_from_u8(rgb_u8)
    ch = np.hypot(cb, cr)
    ok = (y >= y_min) & (y <= y_max)
    hi = ok & (ch >= hi_lo)
    n_hi = int(hi.sum())
    out = dict(n_hi=n_hi, frac_hi=100.0 * n_hi / max(1, int(ok.sum())))
    if n_hi == 0:
        out.update(deg=float("nan"), mean_ch=0.0, peak=float("nan"))
        return out
    w = ch[hi]
    deg = np.degrees(np.arctan2(cr[hi], cb[hi])) % 360.0
    # 彩度加权的圆均值
    s = (w * np.sin(np.radians(deg))).sum()
    c = (w * np.cos(np.radians(deg))).sum()
    out["deg"] = float(np.degrees(np.arctan2(s, c)) % 360.0)
    out["mean_ch"] = float(w.mean())
    # 15° 一格的直方图，取最大桶（与 App 的 hue_hist/band_peak 同粒度）
    idx = (deg / 15.0).astype(np.int32) % 24
    hist = np.bincount(idx, weights=w, minlength=24)
    out["peak"] = float(np.argmax(hist) * 15)
    out["hist"] = hist / hist.sum()
    return out


def fmt(tag, st):
    return ("%-16s 高彩 %5.1f%%  n=%6d  圆均值 %6.1f°  主峰 %5.0f°  平均彩度 %.3f"
            % (tag, st["frac_hi"], st["n_hi"], st["deg"], st["peak"], st["mean_ch"]))


# ---- 主流程 --------------------------------------------------------------

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--page", required=True, help="黑白页（原尺寸）")
    ap.add_argument("--out", default=os.path.join(HERE, "colorize_out", "guided"))
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

    src = Image.open(args.page).convert("RGB")
    rw, rh = src.size
    tw, th = target_size(rw, rh)
    print("原页 %dx%d → 推理 %dx%d" % (rw, rh, tw, th))

    # ② toGray + 缩放（双线性）+ grayPixels
    gray_img = src.convert("L").resize((tw, th), Image.BILINEAR)
    g8 = np.asarray(gray_img, np.uint8).astype(np.float64)
    gray_f = (0.299 * g8 + 0.587 * g8 + 0.114 * g8) / 255.0   # 灰度图三通道相同
    gray_f = auto_levels(gray_f)
    print("autoLevels 后 灰度 min/max/mean = %.3f / %.3f / %.3f"
          % (gray_f.min(), gray_f.max(), gray_f.mean()))

    # ③ 张量 [1,5,th,tw]，ch1..4 = 0（App 现状：无提示）
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = gray_f.astype(np.float32)
    chw = sess.run(None, {sess.get_inputs()[0].name: inp})[0][0]     # [3,th,tw]
    rgb_small = np.clip(chw.transpose(1, 2, 0), 0.0, 1.0)
    rgb_u8 = (rgb_small * 255.0 + 0.5).astype(np.uint8)              # buildBitmap
    print("模型输出 %dx%d，高彩主峰 %.0f°"
          % (tw, th, hue_stats(rgb_u8)["peak"]))

    # ① 低分辨率色度（±0.5 归一化），从 8 位 RGB 取
    _, cb_low, cr_low = ycc_from_u8(rgb_u8)
    cb_low = cb_low.astype(np.float32)
    cr_low = cr_low.astype(np.float32)

    # ② 低分辨率引导：**原页**最近邻取样，与 App 逐行取样同口径
    src_arr = np.asarray(src, np.uint8).astype(np.float64)
    sy = np.clip(((np.arange(th) + 0.5) * rh / th).astype(np.int32), 0, rh - 1)
    sx = np.clip(((np.arange(tw) + 0.5) * rw / tw).astype(np.int32), 0, rw - 1)
    samp = src_arr[sy][:, sx]
    guide = ((0.299 * samp[..., 0] + 0.587 * samp[..., 1] + 0.114 * samp[..., 2])
             / 255.0).astype(np.float32)
    print("引导 guide   mean=%.3f  std=%.3f" % (guide.mean(), guide.std()))

    # ③ 导向滤波系数
    a_cb, b_cb = coeffs(guide, cb_low, CF_R, CF_EPS)
    a_cr, b_cr = coeffs(guide, cr_low, CF_R, CF_EPS)
    for name, a in (("aCb", a_cb), ("aCr", a_cr)):
        print("  %s  min=%+.3f  p1=%+.3f  p50=%+.3f  p99=%+.3f  max=%+.3f"
              % (name, a.min(), np.percentile(a, 1), np.percentile(a, 50),
                 np.percentile(a, 99), a.max()))

    # 全分辨率亮度（Y 取原图）
    lum = (0.299 * src_arr[..., 0] + 0.587 * src_arr[..., 1] + 0.114 * src_arr[..., 2])
    g_full = (lum / 255.0).astype(np.float32)

    # ④ 抑制系数
    li = np.clip(lum.astype(np.int32), 0, 255)
    det = box_filter(g_full, DET_R) * 255.0 - lum                    # 局部均值 − 本像素
    detail = np.clip(det.astype(np.int32), 0, 255)
    k_suppress = (guard_table()[li] * paper_table()[li] * line_table()[detail])
    print("  抑制 k  中位=%.3f  均值=%.3f  k<0.01 的像素占 %.1f%%"
          % (np.median(k_suppress), k_suppress.mean(),
             100.0 * (k_suppress < 0.01).mean()))

    # ⑤ 四种组合
    def compose(use_filter, use_suppress):
        if use_filter:
            cb_f = (upsample_bilinear(a_cb, rw, rh) * g_full
                    + upsample_bilinear(b_cb, rw, rh))
            cr_f = (upsample_bilinear(a_cr, rw, rh) * g_full
                    + upsample_bilinear(b_cr, rw, rh))
        else:
            cb_f = upsample_bilinear(cb_low, rw, rh)
            cr_f = upsample_bilinear(cr_low, rw, rh)
        k = k_suppress if use_suppress else np.ones_like(k_suppress)
        cb = cb_f * 255.0 * k
        cr = cr_f * 255.0 * k
        r = lum + 1.402 * cr
        g = lum - 0.344136 * cb - 0.714136 * cr
        b = lum + 1.772 * cb
        return np.stack([r, g, b], -1).clip(0, 255).astype(np.uint8)

    variants = [
        ("A_bilinear", compose(False, False)),
        ("B_guided", compose(True, False)),
        ("C_full", compose(True, True)),
        ("D_nofilter_full", compose(False, True)),
    ]

    print("\n=== 判据：高彩区（彩度≥0.10）的色相 ===")
    print("模型原始输出（352x512，未经贴回）:")
    print(fmt("raw_352", hue_stats(rgb_u8)))
    results = {}
    for tag, arr in variants:
        st = hue_stats(arr)
        results[tag] = st
        print(fmt(tag, st))

    os.makedirs(args.out, exist_ok=True)
    for tag, arr in variants:
        Image.fromarray(arr, "RGB").save(os.path.join(args.out, tag + ".png"))
    Image.fromarray(rgb_u8, "RGB").save(os.path.join(args.out, "raw_352.png"))

    # ⑥ 逐像素色相位移（A → B），只在高彩像素上算 —— 这是"滤波有没有转色相"的直接证据
    ya, cba, cra = ycc_from_u8(variants[0][1])
    yb, cbb, crb = ycc_from_u8(variants[1][1])
    ch_a = np.hypot(cba, cra)
    ch_b = np.hypot(cbb, crb)
    m = (ya >= 40) & (ya <= 250) & (ch_a >= 0.10) & (ch_b >= 0.05)
    if m.any():
        da = np.degrees(np.arctan2(cra[m], cba[m])) % 360.0
        db = np.degrees(np.arctan2(crb[m], cbb[m])) % 360.0
        diff = (db - da + 180.0) % 360.0 - 180.0
        print("\nA→B 逐像素色相位移（n=%d）：中位 %+.1f°  均值 %+.1f°  "
              "|位移|>90° 的占 %.1f%%"
              % (m.sum(), np.median(diff), diff.mean(), 100.0 * (np.abs(diff) > 90).mean()))
        print("   彩度模长：A %.3f → B %.3f（%.2f×）"
              % (ch_a[m].mean(), ch_b[m].mean(), ch_b[m].mean() / ch_a[m].mean()))

    print("\n已写", args.out)


if __name__ == "__main__":
    main()
