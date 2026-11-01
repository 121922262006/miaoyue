#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""把**真机 dump 出来的张量**和 PC 端推理对齐，把「配色跑偏」夹逼到唯一一层。

## 背景（`docs/交接-20261101-上色配色真机偏差.md` §4）

PC 侧整条链路（预处理 → 模型 → 贴回 → 导向滤波 → 三重抑制）无论怎么组合都只能落在
131°~141°，而真机预览截图是 328°。PC 已经把能排除的都排除完了，剩下的只能是「PC 复现
不出来的真机事实」：真机模型输入的实际像素、真机 ORT 的实际输出。

App 侧 `ColorizeBackend.dumpDebug()` 会在 `filesDir/colorize_debug` 存在时吐出：

| 文件 | 内容 |
|---|---|
| `colorize_in.png` | 模型**输入张量 ch0**（灰度，**已过 autoLevels**），尺寸 = 推理尺寸 |
| `colorize_out_small.png` | 模型**原始输出** [3,H,W] clamp 到 8 位，同尺寸 |

拿这两个文件回 PC：

1. **同一个输入**喂 PC 的 ORT → 和 `colorize_out_small.png` 逐像素比。
   - 若几乎一致 → 真机 ORT **不是**元凶，差异在**输入像素**（`toGray`/`createScaledBitmap` 口径）
   - 若差很多（尤其 Cb/Cr 反号）→ 真机 ORT/fp16 算子实现是元凶
2. 直接量 `colorize_out_small.png` 的色相：**≈328° 还是 ≈131°**，一句话判定差异在推理前还是推理后
3. 给 `--page` 时，再用真机的 `colorize_in.png` 当输入跑完整 compose，看能不能复现真机落盘色
   （★ `--page` 必须给 **dump 同一页** 的原图；compose 段只复刻到 `composeKeepLuma`，
   **不含 `hueCalibrate`** —— 真机落盘的 328° 是校准涂的，见
   `docs/结论-20261101-真机配色跑偏已破案.md`，所以本脚本复现不出冷色是**预期**）

用法：
  python tools/device_probe_check.py --in dev_in.png --out dev_small.png
  python tools/device_probe_check.py --in dev_in.png --out dev_small.png --page raw20.png
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from guided_probe import (  # noqa: E402
    MODEL, auto_levels, coeffs, fmt, hue_stats, upsample_bilinear, ycc_from_u8,
    box_filter, guard_table, paper_table, line_table, DET_R,
)


def load_gray(p):
    """`colorize_in.png` 是灰度的三通道复制，取 R 通道即可。"""
    im = Image.open(p).convert("RGB")
    a = np.asarray(im, np.uint8)
    return a[..., 0].astype(np.float64) / 255.0, im.size


def load_rgb(p):
    im = Image.open(p).convert("RGB")
    return np.asarray(im, np.uint8), im.size


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--in", dest="fin", required=True, help="真机 colorize_in.png")
    ap.add_argument("--out", dest="fout", required=True, help="真机 colorize_out_small.png")
    ap.add_argument("--page", default=None, help="可选：原页，用于继续跑 compose")
    ap.add_argument("--save", default=None, help="可选：把 PC 推理结果存成 PNG")
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

    g, (gw, gh) = load_gray(args.fin)
    dev_rgb, (dw, dh) = load_rgb(args.fout)
    print("真机输入 %dx%d   真机输出 %dx%d" % (gw, gh, dw, dh))
    if (gw, gh) != (dw, dh):
        print("!! 输入/输出尺寸不一致，dump 可能不是同一次推理")
    print("真机输入灰度 min/max/mean = %.3f / %.3f / %.3f" % (g.min(), g.max(), g.mean()))

    th, tw = g.shape
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = g.astype(np.float32)
    pc = sess.run(None, {sess.get_inputs()[0].name: inp})[0][0]
    pc_u8 = (np.clip(pc.transpose(1, 2, 0), 0.0, 1.0) * 255.0 + 0.5).astype(np.uint8)

    dev = dev_rgb.astype(np.int16)
    diff = np.abs(pc_u8.astype(np.int16) - dev)
    n = diff.size
    print("\n== PC 推理（同一输入）vs 真机输出 ==")
    print("  平均|差| %.2f   最大 %d   逐像素全通道全等 %.2f%%   |差|>8 的占 %.2f%%"
          % (diff.mean(), diff.max(),
             100.0 * (diff == 0).mean(), 100.0 * (diff > 8).mean()))

    # 色相口径的关键量：Cb / Cr 的符号与幅值是否一致
    _, cb_p, cr_p = ycc_from_u8(pc_u8)
    _, cb_d, cr_d = ycc_from_u8(dev_rgb)
    same_sign = ((np.sign(cb_p) == np.sign(cb_d)) & (np.sign(cr_p) == np.sign(cr_d)))
    print("  Cb/Cr 同号 %.1f%%   corr(Cb)=%.3f  corr(Cr)=%.3f"
          % (100.0 * same_sign.mean(),
             float(np.corrcoef(cb_p.ravel(), cb_d.ravel())[0, 1]),
             float(np.corrcoef(cr_p.ravel(), cr_d.ravel())[0, 1])))

    print("\n== 色相（判据：彩度加权圆均值）==")
    st_pc = hue_stats(pc_u8)
    st_dev = hue_stats(dev_rgb)
    print(fmt("PC 推理输出", st_pc))
    print(fmt("真机模型输出", st_dev))
    if st_dev["deg"] == st_dev["deg"] and st_pc["deg"] == st_pc["deg"]:
        d = (st_dev["deg"] - st_pc["deg"] + 180.0) % 360.0 - 180.0
        print("  圆均值差（真机 − PC） = %+.1f°" % d)

    if args.save:
        Image.fromarray(pc_u8).save(args.save)
        print("  PC 推理结果已存 %s" % args.save)

    # 纯色度幅值对比：真机「蓝紫皮肤」意味着彩度整体被放大/翻转
    print("\n== 彩度 ==")
    print("  PC 平均彩度 %.3f   真机平均彩度 %.3f"
          % (st_pc["mean_ch"], st_dev["mean_ch"]))

    if not args.page:
        return

    # ---- 用真机输入当引导，跑完整 compose（贴回 + 导向滤波 + 三重抑制）----
    print("\n== 用真机输出继续跑 compose（原页 %s）==" % args.page)
    src = Image.open(args.page).convert("RGB")
    rw, rh = src.size
    src_arr = np.asarray(src, np.uint8).astype(np.float64)
    sy = np.clip(((np.arange(dh) + 0.5) * rh / dh).astype(np.int32), 0, rh - 1)
    sx = np.clip(((np.arange(dw) + 0.5) * rw / dw).astype(np.int32), 0, rw - 1)
    samp = src_arr[sy][:, sx]
    guide = ((0.299 * samp[..., 0] + 0.587 * samp[..., 1] + 0.114 * samp[..., 2])
             / 255.0).astype(np.float32)

    _, cb_low, cr_low = ycc_from_u8(dev_rgb)
    a_cb, b_cb = coeffs(guide, cb_low.astype(np.float32), 5, 1e-4)
    a_cr, b_cr = coeffs(guide, cr_low.astype(np.float32), 5, 1e-4)

    lum = (0.299 * src_arr[..., 0] + 0.587 * src_arr[..., 1] + 0.114 * src_arr[..., 2])
    g_full = (lum / 255.0).astype(np.float32)
    li = np.clip(lum.astype(np.int32), 0, 255)
    det = box_filter(g_full, DET_R) * 255.0 - lum
    detail = np.clip(det.astype(np.int32), 0, 255)
    k = guard_table()[li] * paper_table()[li] * line_table()[detail]

    def up(x):
        return upsample_bilinear(x, rw, rh)

    for tag, use_f in (("A_bilinear", False), ("C_full", True)):
        if use_f:
            cbf = up(a_cb) * g_full + up(b_cb)
            crf = up(a_cr) * g_full + up(b_cr)
            kk = k
        else:
            cbf = up(cb_low.astype(np.float32))
            crf = up(cr_low.astype(np.float32))
            kk = 1.0
        # ★ 色度是 ±0.5 归一化口径，重组前必须 ×255 拉回 ±127.5（与 guided_probe 一致；
        #   漏乘会得到整页灰度、hue_stats 全 nan —— 2026-11-01 首版踩过）
        cb = cbf * 255.0 * kk
        cr = crf * 255.0 * kk
        y = lum
        r = y + 1.402 * cr
        gg = y - 0.344136 * cb - 0.714136 * cr
        b = y + 1.772 * cb
        out = np.clip(np.stack([r, gg, b], -1), 0, 255).astype(np.uint8)
        print(fmt(tag + "(真机输入)", hue_stats(out)))


if __name__ == "__main__":
    main()
