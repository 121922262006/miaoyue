# -*- coding: utf-8 -*-
"""⚠ 已被 `paper_threshold_pick2.py` 取代 —— 本脚本的判据是**错的**，留作教训。

## 错在哪

它把「`y > lo` 区域里真值有颜色的像素占比」当误伤率，据此判定
"0.96 会削掉 5.64%，太危险"，从而把 0.95（实测最优）判成了危险值。

但 `k = 1 - smoothstep(lo, 1.0, y)` 在 `y = lo` 处等于 **1.0** —— 紧贴 `lo` 的像素
一点都不削，真正的削减只发生在 ramp 中段。所以那个比例**把代价算高了**。

正确做法见 `paper_threshold_pick2.py`：真的把保护套上去，量**残余彩度**与真值彩度的
差（gap），取 |gap| 最小的 `lo`。结果是 **0.95**，gap = +0.0003。

教训：**定阈值时要量"施加之后的结果"，不要量"施加的范围"。**

---

原始说明（保留，说明当初想解决什么）：

定「纸白保护」的阈值：0.96 还是 0.98？

## 为什么不能靠肉眼

`final_cmp.png` 里 B(0.96) 和 C(0.98) 两列几乎分不出来 —— 差别只在
"亮度 0.96~0.98 之间那一窄条像素有没有被收掉色度"。这一条像素在两列图上
各占不到 1%，放大到能看清又失真。

## 换一个有依据的判法：问真值

纸白保护的假设是「**亮度接近纯白的地方，真人也画成白的**」。
这个假设可以直接验证 —— 手上有 3 张带真值的全彩页（ComfyUI 生成，
褪成黑白喂模型、原彩图当基准）。量两件事：

  A. **真值自己在 Y>t 区域的彩度是多少？**
     如果真值在这里也是白的（彩度≈0），那保护它就是对的，且不会误伤任何东西。

  B. **模型在 Y>t 区域比真值多涂了多少？**
     差值就是"廉价感"的来源。差值越大，越说明该保护。

  C. **误伤面**：真值在 Y>t 区域**确实有颜色**（彩度>15）的像素占多少？
     这个比例就是 0.96 相对 0.98 多付出的代价。比例极小 → 可以放心用 0.96。

用法：
    python tools/paper_threshold_pick.py
"""
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402

GEN = os.path.join(HERE, "real_samples_gen")
MODEL = C.MODEL
PAGES = ["col_school", "col_street", "col_park"]
# 待评的候选阈值（对应 Kotlin 侧 paper_protect 的 lo，hi 固定 1.0）
THRESHOLDS = [0.90, 0.93, 0.95, 0.96, 0.97, 0.98, 0.99]


def chroma_of(rgb):
    """rgb: (H,W,3) 0..255 → (Y 0..1, 彩度 0..255)"""
    a = np.asarray(rgb, dtype=np.float32) / 255.0
    y, cb, cr = C.ycc(a)
    # C.ycc 的 cb/cr 是 -128..127 口径，除以 255 后才是归一化色度
    return y, np.hypot(cb, cr) * 255.0


def main():
    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
    cap = 512

    # 汇总累加器：{t: [真值彩度, 模型彩度, 有真色像素数, 该区域像素数]}
    acc = {t: [0.0, 0.0, 0, 0] for t in THRESHOLDS}
    total_px = 0

    for name in PAGES:
        gt = Image.open(os.path.join(GEN, name + ".png")).convert("RGB")
        gy, gc = chroma_of(gt)

        # 模型输出（褪成黑白当输入）
        bw = Image.fromarray(
            (0.299 * np.asarray(gt, np.float32)[:, :, 0]
             + 0.587 * np.asarray(gt, np.float32)[:, :, 1]
             + 0.114 * np.asarray(gt, np.float32)[:, :, 2]).astype(np.uint8), "L")
        inp, (tw, th) = C.prep(bw, cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        # 色度放大回全尺寸（与 Kotlin 的双线性口径一致）
        _, mcb, mcr = C.ycc(np.asarray(small, np.float32))
        mcb = np.asarray(Image.fromarray(np.clip(mcb + 128, 0, 255).astype(np.uint8), "L")
                         .resize(gt.size, Image.BILINEAR), np.float32) - 128.0
        mcr = np.asarray(Image.fromarray(np.clip(mcr + 128, 0, 255).astype(np.uint8), "L")
                         .resize(gt.size, Image.BILINEAR), np.float32) - 128.0
        mc = np.hypot(mcb, mcr)
        # ★ 用**原图亮度**判定区域，不是模型输出的亮度 —— 保护是按 Y 做的，
        #   而重组后的 Y 就是原图 Y。
        y = gy

        total_px += y.size
        print("\n=== %s %dx%d ===" % (name, gt.width, gt.height))
        print("%6s %8s %8s %8s %8s %8s" % ("阈值", "区域占比", "真值彩度", "模型彩度", "多涂", "真色占比"))
        for t in THRESHOLDS:
            m = y > t
            n = int(m.sum())
            if n == 0:
                continue
            g = float(gc[m].mean())
            mm = float(mc[m].mean())
            # 「真色」= 真值在这块区域确实上了色（彩度 > 15，肉眼可辨）
            real = int((gc[m] > 15).sum())
            acc[t][0] += g * n
            acc[t][1] += mm * n
            acc[t][2] += real
            acc[t][3] += n
            print("%6.2f %7.2f%% %8.2f %8.2f %8.2f %7.2f%%" % (
                t, 100.0 * n / y.size, g, mm, mm - g, 100.0 * real / n))

    print("\n=== 三页合计 ===")
    print("%6s %8s %8s %8s %8s %8s" % ("阈值", "区域占比", "真值彩度", "模型彩度", "多涂", "真色占比"))
    for t in THRESHOLDS:
        g, mm, real, n = acc[t]
        if n == 0:
            continue
        print("%6.2f %7.2f%% %8.2f %8.2f %8.2f %7.2f%%" % (
            t, 100.0 * n / total_px, g / n, mm / n, (mm - g) / n, 100.0 * real / n))

    print("""
判读方法
--------
* 「真值彩度」≈0  → 真人上色在这里就是白的，保护它**零代价**。
* 「真色占比」很小 → 该阈值真正会削掉的彩色像素比例，越小越安全。
* 阈值越低，覆盖的亮区越大、清得越干净，但「真色占比」也越高。
  → 选**真色占比开始明显上升**之前的那个最保守的数。
""")


if __name__ == "__main__":
    main()
