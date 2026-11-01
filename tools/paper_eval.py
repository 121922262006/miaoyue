#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""纸白保护：把「只看亮度」改成「亮度 × 模型彩度」，量它到底救回多少颜色。

## 问题的形状

现状 `k = 1 − smoothstep(0.95, 1.0, Y)`。它假设"接近纯白 = 纸"。
但**纯白填充的皮肤/白衬衫在数值上就是纸**，于是：

    纯数字线稿一页：模型彩度 6.67 → 纸白保护后 1.29（只剩 19%）
    同一页扫描化（白点 246）：模型 8.02 → 7.06（保住 88%）

不是模型不行，是判据缺一维：**模型自己在那一块涂了很重的颜色**，
说明它认为是皮肤而不是纸 —— 这个信息被"亮度取原图"丢掉了。

## 改法（本脚本要验证的）

    paper(Y, C) = 1 − smoothstep(lo,1,Y) · (1 − smoothstep(cLo,cHi,C))

C = 模型输出该像素的彩度（`hypot(cb,cr)`，±0.5 归一化口径）。
- 纸/气泡：模型只涂一层很淡的奶黄 → C 小 → 第二项 ≈ 0 → **照旧削干净**；
- 皮肤/衣服：模型涂得很重 → C 大 → 第二项 ≈ 1 → **不削**。

## 要看的两个数（互相拉扯，必须一起看）

- `retain` = 最终彩度 / 模型彩度。**越高越好**（现在的痛点是它太低）；
- `paper` = 原图 Y>235 像素的平均彩度。**越低越好**（奶黄/脏纸）。
  理想是 retain 大幅上升而 paper 基本不动。

## 用法

    python tools/paper_eval.py                 # 全部变体
    python tools/paper_eval.py --only book     # 只跑数字线稿
    python tools/paper_eval.py --cache c.npz   # 复用推理结果（快）
"""
import argparse
import glob
import os
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import colorize_quality_eval as Q  # noqa: E402
import fast_guided_check as F  # noqa: E402
import line_dechroma_eval as L  # noqa: E402

# (标签, cLo, cHi)。cHi=None 表示退回现状（只看亮度）
#
# 阈值为什么这么小：模型在纯白线稿上给的颜色本身就淡 ——
# 实测脸区（导向滤波后）彩度只有 **0.016~0.024**（±0.5 口径，255 刻度上 4~6）。
# 一开始按"重彩"的直觉设 0.05/0.14，结果脸也过不了阈值，等于没改。
VARIANTS = [
    ("A 现状（只看亮度）", None, None),
    ("B 彩度感知 0.004/0.012", 0.004, 0.012),
    ("C 彩度感知 0.006/0.016", 0.006, 0.016),
    ("D 彩度感知 0.008/0.020", 0.008, 0.020),
    ("E 彩度感知 0.010/0.025", 0.010, 0.025),
    ("F 彩度感知 0.012/0.030", 0.012, 0.030),
]


def paper_ring(rgb, gray, frac=0.05):
    """纸的代理指标：外圈 5% 边框里"亮且平"的像素平均彩度。

    为什么不用现成的 `paper`（Y>235）：纯数字页上**皮肤也是 Y=255**，
    那个指标把脸也算进"纸"里了 —— 在重灾区它反而会奖励"把脸涂白"。
    外圈基本只有纸，是这类页唯一干净的对照。
    """
    a = np.asarray(rgb, np.float32) / 255.0
    _, cb, cr = C.ycc(a)
    c = np.hypot(cb, cr)
    h, w = c.shape
    m = int(min(h, w) * frac)
    ring = np.zeros_like(c, bool)
    ring[:m, :] = ring[-m:, :] = True
    ring[:, :m] = ring[:, -m:] = True
    ring &= gray > 0.90
    return float(c[ring].mean()) if ring.any() else float("nan")


def smoothstep(t):
    t = np.clip(t, 0, 1)
    return t * t * (3 - 2 * t)


def paper_k(y, c, c_lo, c_hi, lo=L.PAPER_LO):
    """返回逐像素的纸白抑制系数（1 = 不削，0 = 完全削掉）。"""
    pw = smoothstep((y - lo) / (1.0 - lo))          # 1 = 纸白
    if c_hi is None:
        return 1.0 - pw
    keep = smoothstep((c - c_lo) / (c_hi - c_lo))   # 1 = 模型坚持这里有颜色
    return 1.0 - pw * (1.0 - keep)


def infer_all(sess, files, cap, cache=None):
    """推理并缓存（后处理很便宜，推理很贵；调参要反复跑后处理）。

    ★ 缓存按**页名**取，不按下标。按下标取的话，只要 `--pages` 换一组
    顺序/子集就会静默拿到别的页的数据（改一个参数、结论全错，且看不出来）。
    老缓存没有 `names` 键，退回下标匹配。
    """
    if cache and os.path.exists(cache):
        z = np.load(cache, allow_pickle=True)
        idx = None
        if "names" in z:
            idx = {str(n): i for i, n in enumerate(z["names"])}
        out = []
        for i, f in enumerate(files):
            k = idx.get(os.path.basename(f)) if idx is not None else i
            if k is None or "y%d" % k not in z:
                out = []
                break
            out.append(dict(name=os.path.basename(f), size=tuple(z["sz%d" % k]),
                            y=z["y%d" % k], cbl=z["cb%d" % k], crl=z["cr%d" % k],
                            gl=z["gl%d" % k], gray=z["g%d" % k]))
        if out:
            print("复用缓存 %s（%d 页）" % (cache, len(out)))
            return out

    out = []
    for i, f in enumerate(files):
        im = Image.open(f).convert("RGB")
        bw = Q.desaturate(im)
        inp, (tw, th) = C.prep(bw.convert("L"), cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        y, _, _ = Q.ycc_planes(bw, small, im.size)
        gl = np.asarray(bw.convert("L").resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        _, cb, cr = C.ycc(np.asarray(small, np.float32))
        out.append(dict(name=os.path.basename(f), size=im.size, y=y,
                        cbl=cb / 255.0, crl=cr / 255.0, gl=gl,
                        gray=np.asarray(bw.convert("L"), np.float32) / 255.0))
        print("  推理 %2d/%d %-22s %s" % (i + 1, len(files), os.path.basename(f)[:22],
                                          im.size), flush=True)
    if cache:
        d = {"names": np.array([r["name"] for r in out])}
        for i, r in enumerate(out):
            d["y%d" % i] = r["y"]
            d["cb%d" % i] = r["cbl"]
            d["cr%d" % i] = r["crl"]
            d["gl%d" % i] = r["gl"]
            d["g%d" % i] = r["gray"]
            d["sz%d" % i] = np.array(r["size"])
        np.savez_compressed(cache, **d)
        print("已写缓存 %s" % cache)
    return out


def gray_rgb(d):
    """metrics() 要三通道（它自己算 luma），传单通道会 IndexError。"""
    g = (d["gray"] * 255).astype(np.uint8)
    return Image.fromarray(g, "L").convert("RGB")


def run_variant(d, c_lo, c_hi, with_line=True):
    """完整后处理，只把纸白保护换成变体。

    返回 (输出 RGB, **纸白保护前**的彩度图)。后者是 `retain` 的分母 ——
    它才是"纸白保护扔掉了多少"的直接口径（模型彩度是小图分辨率，不能直接比）。
    """
    y = d["y"]
    cb = F.fast_guided(y, d["cbl"], d["gl"], L.GUIDE_R, 0, L.GUIDE_EPS)
    cr = F.fast_guided(y, d["crl"], d["gl"], L.GUIDE_R, 0, L.GUIDE_EPS)
    pre = np.hypot(cb, cr)
    k = paper_k(y, pre, c_lo, c_hi)
    cb = cb * k
    cr = cr * k
    if with_line:
        kl = L.line_k(d["gray"] * 255.0)
        cb = cb * kl
        cr = cr * kl
    return Q.recombine(y, cb, cr), pre


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="")
    ap.add_argument("--dir", default="", help="只跑这个目录里的图（优先于 --only）")
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--cache", default=os.path.join(HERE, "paper_cache.npz"))
    args = ap.parse_args()

    files = []
    if args.dir:
        files = sorted(glob.glob(os.path.join(args.dir, "*")))
    elif "real" in args.only or not args.only:
        files += sorted(glob.glob(os.path.join(HERE, "real_samples", "*")))
    if not args.dir and ("book" in args.only or not args.only):
        files += sorted(glob.glob(os.path.join(HERE, "test_book_scan", "*")))
    if not args.dir and ("digital" in args.only or not args.only):
        # ★ 纯数字线稿才是重灾区（白点 = 255，与纸完全重合）
        files += sorted(glob.glob(os.path.join(HERE, "test_book", "*.png")))
    if not files:
        raise SystemExit("没有样本")

    import onnxruntime as ort
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
    print("样本 %d 页" % len(files))
    data = infer_all(sess, files, args.cap, args.cache)

    # 参照：纸白保护**之前**的彩度（现状那一档的输出即基线）
    base_rgb, _ = run_variant(data[0], None, None)
    base_refs = [np.hypot(*C.ycc(np.asarray(run_variant(d, None, None)[0],
                                            np.float32) / 255.0)[1:]) for d in data]

    print()
    print("%-24s %8s %8s %9s %8s %8s" % (
        "变体", "retain", "paper", "纸环", "meanC", "bleed"))
    base_paper = None
    base_ring = None
    for label, c_lo, c_hi in VARIANTS:
        ms = []
        rings = []
        for d, ref in zip(data, base_refs):
            rgb, pre = run_variant(d, c_lo, c_hi)
            m = Q.metrics(rgb, gray_rgb(d), ref_chroma=ref)
            a = np.asarray(rgb, np.float32) / 255.0
            _, cb2, cr2 = C.ycc(a)
            m["retain"] = float(np.hypot(cb2, cr2).mean() / max(pre.mean(), 1e-6))
            ms.append(m)
            rings.append(paper_ring(rgb, d["gray"]))
        n = len(ms)
        avg = {k: sum(m[k] for m in ms) / n for k in ms[0]}
        ring = float(np.nanmean(rings))
        if c_hi is None:
            base_paper, base_ring = avg["paper"], ring
        print("%-24s %8.3f %8.4f %9.4f %8.4f %8.4f" % (
            label, avg["retain"], avg["paper"], ring, avg["meanC"], avg["bleed"]))
    print("（纸环 = 外圈 5% 边框的平均彩度。纯数字页上只有它能把「纸」和「脸」分开，"
          "现成的 paper 指标会把脸算成纸）")
    print("（目标：retain 大幅升，纸环 基本不动。纸环现状 %.4f）" % base_ring)

    # 逐页明细（现状 vs 推荐），看收益是不是集中在"纯白页"上
    print()
    print("逐页：%-22s %10s %10s %12s" % ("页", "retain 现状", "retain 新", "paper 现状→新"))
    best = VARIANTS[3]
    for d, ref in zip(data, base_refs):
        r1, pre1 = run_variant(d, None, None)
        r2, pre2 = run_variant(d, best[1], best[2])
        m1 = Q.metrics(r1, gray_rgb(d))
        m2 = Q.metrics(r2, gray_rgb(d))
        a1 = np.asarray(r1, np.float32) / 255.0
        a2 = np.asarray(r2, np.float32) / 255.0
        ret1 = np.hypot(*C.ycc(a1)[1:]).mean() / max(pre1.mean(), 1e-6)
        ret2 = np.hypot(*C.ycc(a2)[1:]).mean() / max(pre2.mean(), 1e-6)
        print("       %-22s %10.3f %10.3f   %.4f→%.4f" % (
            d["name"][:22], ret1, ret2, m1["paper"], m2["paper"]))


if __name__ == "__main__":
    main()
