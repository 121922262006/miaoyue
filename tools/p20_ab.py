#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""第 20 页上色 A/B：校准前 vs 校准后，出**原尺寸**图供肉眼判断。

## 为什么需要

`docs/screenshots/彩页校准-真机-第20页-0.13.52.png` 是**弹窗里缩到 400px 宽**的截图，
在那个尺寸上"蓝色头发 + 粉色荷叶边 + 蓝格裙"看着还行 —— 但用户是在手机全屏看的。

缩略图会掩盖两类问题：
  1. 模型输出被 352×512 推理尺寸限制，放大到 800×1135 后的**模糊/色块**；
  2. `PaletteStore.calibrate` 涂色后的**边界生硬**（按彩度闸门切，闸门边上突变）。

所以必须在**原尺寸**下看，而且要把「涂色前」也出一份 —— 否则永远说不清
那 9.5% 是救了这个页面还是毁了它。

## 输出

  <out>/a_raw.png    模型原始输出 + composeKeepLuma（0.13.50 的口径）
  <out>/b_cal.png    再叠一次 App 的色相校准（0.13.52 的口径）
  <out>/crop_*_{a,b}.png  两版同一处局部（2 倍放大），看边界

用法:
  python tools/p20_ab.py --color color01.png --page raw20.png
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from color_gap import compose_keep_luma, colorize, ycc  # noqa: E402
import hue_ref  # noqa: E402


def paint_app_style(rgb_img, ref_img):
    """复现 PaletteStore.calibrate 的 ③涂色（口径与 hue_ref 一致）。"""
    rgb01 = np.asarray(rgb_img, np.float32) / 255.0
    y, _, _, ch = ycc(rgb01)
    ok = (y >= 40) & (y <= 250)
    p99 = float(np.percentile(ch[ok], 99)) if ok.any() else 0.0
    lo = min(max(hue_ref.HI_LO, p99), hue_ref.HI_HI)      # decideGate
    # ★ chroma_hue 内部自己 /255，这里必须传 0..255
    ref = hue_ref.ref_chroma_vec(np.asarray(ref_img))
    if ref is None:
        return rgb_img, None
    ref_cb, ref_cr = ref
    hist = hue_ref.hue_hist(rgb_img, lo)
    if hist is None:
        return rgb_img, None
    peak = hue_ref.band_peak(hist)
    if peak is None:
        return rgb_img, None
    center, width, _ = peak
    st = hue_ref.hi_stats(rgb_img, lo)
    if st is None:
        return rgb_img, None
    deg, mean_ch, frac = st
    delta = hue_ref.ang_diff(deg, np.degrees(np.arctan2(ref_cr, ref_cb)) % 360.0)
    out = hue_ref.paint_band(rgb_img, ref_cb, ref_cr, center, width, lo, lo + 0.06)
    return out, dict(lo=lo, p99=p99, peak=center, band=width, delta=delta,
                     hiFrac=frac, meanCh=mean_ch,
                     refdeg=np.degrees(np.arctan2(ref_cr, ref_cb)) % 360.0)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True, help="彩页（取基准色）")
    ap.add_argument("--page", required=True, help="要上色的黑白页")
    ap.add_argument("--cap", type=int, default=512, help="推理长边（App 是 512）")
    ap.add_argument("--out", default=os.path.join(HERE, "colorize_out", "p20ab"))
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(
        os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx"),
        providers=["CPUExecutionProvider"],
    )

    gray = Image.open(args.page).convert("L")
    ref = Image.open(args.color).convert("RGB")
    raw, (tw, th) = colorize(sess, gray, cap=args.cap)
    composed = compose_keep_luma(gray, raw)
    print("推理尺寸 %dx%d" % (tw, th))

    b, info = paint_app_style(composed, ref)
    if info:
        print("校准：闸 %.3f p99 %.3f 主峰 %.0f° 段宽 %.0f° 高彩 %.1f%% 参考色相 %.0f° Δ%.0f°"
              % (info["lo"], info["p99"], info["peak"], info["band"],
                 100 * info["hiFrac"], info["refdeg"], info["delta"]))
    else:
        print("校准：统计失败（未涂色）")

    a = composed
    b = Image.fromarray(np.clip(b, 0, 255).astype(np.uint8), "RGB")
    os.makedirs(args.out, exist_ok=True)
    a.save(os.path.join(args.out, "a_raw.png"))
    b.save(os.path.join(args.out, "b_cal.png"))

    w, h = a.size
    boxes = {
        "face": (int(w * 0.33), int(h * 0.05), int(w * 0.62), int(h * 0.30)),
        "ruffle": (int(w * 0.10), int(h * 0.48), int(w * 0.55), int(h * 0.72)),
        "plaid": (int(w * 0.55), int(h * 0.45), int(w * 0.85), int(h * 0.68)),
    }
    for name, box in boxes.items():
        for tag, im in (("a", a), ("b", b)):
            c = im.crop(box)
            c = c.resize((c.width * 2, c.height * 2), Image.NEAREST)
            c.save(os.path.join(args.out, "crop_%s_%s.png" % (name, tag)))
    print("已写", args.out)


if __name__ == "__main__":
    main()
