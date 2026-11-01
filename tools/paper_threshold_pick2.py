# -*- coding: utf-8 -*-
"""定「纸白保护」的阈值 —— 直接量**施加保护后的残余彩度**，与真值比。

## 上一版为什么不够

`paper_threshold_pick.py` 数的是「y > lo 区域里有多少像素真值有颜色」，
看着像误伤率。但 `k = 1 - smoothstep(lo, 1.0, y)` 在 `y = lo` 处是 **1.0**，
也就是**一点都不削** —— 紧贴 lo 的那批像素完全不受影响。所以那个比例把
代价算高了，不能拿来定阈值。

## 本脚本的判据

对每个候选 lo，真的把 `paper_protect` 套上去，然后量：

  residual  施加保护后，该区域**剩下的**平均彩度
  gt        真值在该区域的平均彩度
  gap       residual - gt —— **最接近 0 的阈值最好**
            >0 = 还留着假色（廉价感没清干净）
            <0 = 削过头（把真该有的颜色也削了）

「最接近 0」同时兼顾两头，不用在"清得干净"和"不误伤"之间手工权衡。

## 注意

gap 是按**整个 Y>0.90 的区域**量的（不是按各自阈值覆盖的区域），
这样不同 lo 之间才是同一个分母、可以直接比。

用法：
    python tools/paper_threshold_pick2.py
"""
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402

GEN = os.path.join(HERE, "real_samples_gen")
PAGES = ["col_school", "col_street", "col_park"]
LO_LIST = [0.90, 0.92, 0.94, 0.95, 0.96, 0.97, 0.98, 0.99]

# 统一的分母：Y 高于这个值的像素（比任何候选 lo 都低，保证每个 lo 都覆盖到它的核心区）
EVAL_Y = 0.90


def smoothstep_k(y, lo, hi=1.0):
    t = np.clip((y - lo) / (hi - lo), 0, 1)
    return 1.0 - t * t * (3 - 2 * t)


def main():
    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])

    # 每个 lo 累加：residual*n, gt*n, n
    acc = {lo: [0.0, 0.0, 0] for lo in LO_LIST}
    n_total = 0

    for name in PAGES:
        gt = Image.open(os.path.join(GEN, name + ".png")).convert("RGB")
        arr = np.asarray(gt, np.float32)
        y = (0.299 * arr[:, :, 0] + 0.587 * arr[:, :, 1] + 0.114 * arr[:, :, 2]) / 255.0
        _, gcb, gcr = C.ycc(arr / 255.0)
        gc = np.hypot(gcb, gcr)

        # 模型输出
        bw = Image.fromarray((y * 255).astype(np.uint8), "L")
        inp, (tw, th) = C.prep(bw, 512)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        _, mcb, mcr = C.ycc(np.asarray(small, np.float32))
        # 色度双线性放大回全尺寸（与 Kotlin 同口径）
        mcb = (np.asarray(Image.fromarray(np.clip(mcb + 128, 0, 255).astype(np.uint8), "L")
                          .resize(gt.size, Image.BILINEAR), np.float32) - 128.0) / 255.0
        mcr = (np.asarray(Image.fromarray(np.clip(mcr + 128, 0, 255).astype(np.uint8), "L")
                          .resize(gt.size, Image.BILINEAR), np.float32) - 128.0) / 255.0

        m = y > EVAL_Y
        n = int(m.sum())
        n_total += n
        print("\n=== %s  评测区(Y>%.2f)占 %.1f%% ===" % (name, EVAL_Y, 100.0 * n / y.size))
        print("%6s %10s %10s %9s" % ("lo", "残余彩度", "真值彩度", "gap"))
        for lo in LO_LIST:
            k = smoothstep_k(y, lo)
            res = np.hypot(mcb * k, mcr * k)
            r = float(res[m].mean())
            g = float(gc[m].mean())
            acc[lo][0] += r * n
            acc[lo][1] += g * n
            acc[lo][2] += n
            print("%6.2f %10.4f %10.4f %+9.4f" % (lo, r, g, r - g))

    print("\n=== 三页合计（同一分母，可直接比）===")
    print("%6s %10s %10s %9s %8s" % ("lo", "残余彩度", "真值彩度", "gap", "|gap|"))
    best = None
    for lo in LO_LIST:
        r, g, n = acc[lo]
        r /= n
        g /= n
        gap = r - g
        print("%6.2f %10.4f %10.4f %+9.4f %8.4f" % (lo, r, g, gap, abs(gap)))
        if best is None or abs(gap) < best[1]:
            best = (lo, abs(gap))
    print("\n→ |gap| 最小的是 lo = %.2f" % best[0])


if __name__ == "__main__":
    main()
