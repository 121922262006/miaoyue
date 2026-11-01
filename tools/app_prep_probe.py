#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""App 的**预处理**到底改了什么：裁白边 + 自动色阶 vs 直接喂原页。

## 为什么查这个

同一个模型、同一个 352×512 推理尺寸，PC 端跑出来是**橙发 + 暖肤**，
真机 App 跑出来是**蓝发 + 冷白肤**（见 docs/screenshots/彩页校准-真机-第20页-0.13.52.png）。
模型是确定性的，差异只能来自**喂进去的图**。

App 在推理前做了两件 PC 端没做的事（`ColorizeBackend.enhance`）：

  1. `findContentRect` —— 在 128 宽的缩略图上找"有内容"的矩形，**裁掉白边**，
     再按内容区的宽高比缩到 512 长边（`prep` 的 PC 版是整页等比缩）；
  2. `autoLevels` —— 按 1%/99% 分位把灰度拉回 0..1。
     理由是"书库里存的页被自家管线修过，反差被压平，模型认不出内容"。

这两步都会**改变输入图的对比度分布**，而这个模型对输入是敏感的（提示通道都那么敏感，
灰度通道更不必说）。如果冷/暖的差异来自这里，那它就是**预处理选错了**，不是模型的上限 ——
那是这一整轮排查里唯一还能动手的地方。

## 输出

  <out>/plain.png   整页等比缩到 512（PC 口径）
  <out>/app.png     裁白边 + 自动色阶（App 口径）
  <out>/cmp.png     彩页 | plain | app

用法:
  python tools/app_prep_probe.py --color color01.png --page raw20.png
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

from color_gap import compose_keep_luma, ycc  # noqa: E402
from hint_alpha import ref_rgb01  # noqa: E402


def round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def content_rect(gray):
    """复刻 ColorizeBackend.findContentRect（128 宽缩略图上扫，2% 安全边）。"""
    w, h = gray.size
    tw = 128
    th = max(8, min(4096, int(h * tw / w)))
    small = np.asarray(gray.resize((tw, th), Image.BILINEAR), np.float32) / 255.0

    def dark(x, y):
        return small[y, x] < 0.9

    darkm = small < 0.9
    rows = darkm.any(axis=1)
    cols = darkm.any(axis=0)
    if not rows.any():
        return None
    top = int(np.argmax(rows))
    bottom = th - 1 - int(np.argmax(rows[::-1]))
    left = int(np.argmax(cols))
    right = tw - 1 - int(np.argmax(cols[::-1]))
    m = 0.02
    x0 = int(max(0, min(w, (left / tw - m) * w)))
    y0 = int(max(0, min(h, (top / th - m) * h)))
    x1 = int(max(0, min(w, (right / tw + m) * w)))
    y1 = int(max(0, min(h, (bottom / th + m) * h)))
    if x1 - x0 < w * 0.5 or y1 - y0 < h * 0.5:
        return None
    if (x0, y0, x1, y1) == (0, 0, w, h):
        return None
    return x0, y0, x1, y1


def auto_levels(g):
    """复刻 ColorizeBackend.autoLevels（1%/99% 分位拉伸到 0..1）。"""
    hist = np.bincount((np.clip(g, 0, 1) * 255).astype(np.int32).ravel(), minlength=256)
    n = g.size
    lo_t = int(n * 0.01)
    hi_t = int(n * 0.99)
    acc = np.cumsum(hist)
    lo = int(np.searchsorted(acc, lo_t)) / 255.0
    hi = int(np.searchsorted(acc, hi_t)) / 255.0
    if hi - lo < 1e-3:
        return g
    return np.clip((g - lo) / (hi - lo), 0.0, 1.0)


def infer(sess, arr01):
    th, tw = arr01.shape
    inp = np.zeros((1, 5, th, tw), np.float32)
    inp[0, 0] = arr01
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    return Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")


def stats(img, box, label):
    a = np.asarray(img.crop(box), np.float32) / 255.0
    y, cb, cr, ch = ycc(a)
    ok = (y >= 40) & (y <= 250)
    if ok.sum() < 50:
        print("%-8s 采样太少" % label)
        return
    w = ch[ok].astype(np.float64)
    s = w.sum()
    if s <= 0:
        print("%-8s 彩度全 0" % label)
        return
    deg = float(np.degrees(np.arctan2((cr[ok] * w).sum() / s, (cb[ok] * w).sum() / s)) % 360)
    print("%-8s 色相 %.0f°  平均彩度 %.3f  平均亮度 %.0f" % (label, deg, float(ch[ok].mean()),
                                                       float(y[ok].mean())))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--color", required=True)
    ap.add_argument("--page", required=True)
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--out", default=os.path.join(HERE, "colorize_out", "app_prep"))
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(
        os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx"),
        providers=["CPUExecutionProvider"],
    )
    gray = Image.open(args.page).convert("L")
    ref = Image.open(args.color).convert("RGB")
    w, h = gray.size

    # --- A：整页等比缩（PC 口径） ---
    s = min(1.0, args.cap / float(max(w, h)))
    twA, thA = round32(w * s), round32(h * s)
    aA = np.asarray(gray.resize((twA, thA), Image.LANCZOS), np.float32) / 255.0
    rawA = infer(sess, aA)
    compA = compose_keep_luma(gray, rawA.resize(gray.size, Image.LANCZOS))

    # --- B：裁白边 + 自动色阶（App 口径） ---
    rect = content_rect(gray)
    print("内容区:", rect if rect else "无（整页都算内容）")
    if rect:
        crop = gray.crop(rect)
    else:
        crop = gray
    cw, chh = crop.size
    s2 = min(1.0, args.cap / float(max(cw, chh)))
    twB, thB = round32(cw * s2), round32(chh * s2)
    aB = np.asarray(crop.resize((twB, thB), Image.LANCZOS), np.float32) / 255.0
    aB_raw = aB.copy()
    aB = auto_levels(aB)
    print("推理尺寸 A=%dx%d  B=%dx%d；自动色阶把 [%.3f,%.3f] 拉到 [%.3f,%.3f]"
          % (twA, thA, twB, thB, float(aB_raw.min()), float(aB_raw.max()),
             float(aB.min()), float(aB.max())))
    rawB = infer(sess, aB)
    if rect:
        # 贴回原位（简化：整页画布，内容区填上色结果）
        full = Image.new("RGB", gray.size, (255, 255, 255))
        full.paste(rawB.resize((rect[2] - rect[0], rect[3] - rect[1]), Image.LANCZOS), rect[:2])
        rawB_full = full
    else:
        rawB_full = rawB.resize(gray.size, Image.LANCZOS)
    compB = compose_keep_luma(gray, rawB_full)

    os.makedirs(args.out, exist_ok=True)
    compA.save(os.path.join(args.out, "plain.png"))
    compB.save(os.path.join(args.out, "app.png"))

    # 脸：右侧戴帽子那位
    box = (int(w * 0.33), int(h * 0.05), int(w * 0.62), int(h * 0.32))
    stats(ref, (int(ref.width * 0.3), int(ref.height * 0.2), int(ref.width * 0.62),
                int(ref.height * 0.42)), "彩页脸")
    stats(compA, box, "A 整页")
    stats(compB, box, "B App口径")

    th = 900
    parts = []
    for im in (ref, compA, compB):
        parts.append(im.resize((int(im.width * th / im.height), th), Image.LANCZOS))
    W = sum(p.width for p in parts)
    sheet = Image.new("RGB", (W, th), (255, 255, 255))
    x = 0
    for p in parts:
        sheet.paste(p, (x, 0))
        x += p.width
    sheet.save(os.path.join(args.out, "cmp.png"))
    print("已写", args.out)


if __name__ == "__main__":
    main()
