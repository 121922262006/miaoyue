#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""用第一页彩页的**发色/衣服色**校准黑白页：只转高彩区的色相。

## 为什么不是「吸附到调色板」

`Palette.snap`（现有 App 逻辑）是"把每个像素吸到最近的调色板色"。
实测在真书上**几乎无效**：模型给这个角色涂橙棕发 (200,150,100)，
彩页是浅蓝 (137,176,228)，redmean 距离 **227** —— 远超任何合理门限，
被完全挡住。而且 k-means 调色板的最近邻天然改不了色相：
橙棕的最近邻是米黄，永远变不成蓝。

## 分层观察（这本 69 页真书，`01/67/68/69` 是彩页）

| | 低彩 | 中彩 | **高彩** |
|---|---|---|---|
| 彩页 67 | 315° 蓝 | 135° 肤 | **315° 蓝**（发/衣） |
| 黑白页 20 | 135° | 135° 肤 | **135° 橙**（发/衣） |

**肤色在中彩层，两边一致（不该动）；发色/衣服在高彩层，差 180°。**
所以按彩度分层做色相旋转，正好只动头发衣服、不动皮肤。

## 两道安全闸（都是实测出来的）

1. `hiFrac < 0.12` —— 高彩像素占全页比例。
   31 页（女孩被打、背景速度线）模型给整页涂了高饱和红棕，高彩占 **18.3%**、
   彩度 0.217。那不是"发色"，是整页的色调，转 180° 会**整个人发绿**。
   20 页是 7.1%、05 是 7.5% —— 这才是"局部发色"。
2. `|delta| > 60°` —— 彩页和本页的高彩主色差得不够多就不动，
   免得为了统一而制造没必要的色偏。

## 用法

    python tools/hue_ref.py --dir tools/real_book/pages --ref 01,67,68,69 \
        --cache tools/pc_real4.npz --sheet tools/bench_out/hue_ref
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
import paper_cc as PC  # noqa: E402
import paper_eval as P  # noqa: E402

# 高彩区的彩度带（±0.5 口径）。lo 定在 0.13 是实测：
# 0.06 时皮肤也会被卷进去（05 页脸发青），0.13 时只覆盖头发/浓色衣服。
HI_LO = 0.13
HI_HI = 0.22

# 安全闸
MAX_HI_FRAC = 0.12
MIN_DELTA_DEG = 60.0


def chroma_hue(rgb):
    a = np.asarray(rgb, np.float32) / 255.0
    y, cb, cr = C.ycc(a)
    return y, cb, cr, np.hypot(cb, cr)


def hi_stats(rgb, lo=HI_LO, hi=HI_HI):
    """高彩区的 (加权圆均值色相, 平均彩度, 占全页比例)。"""
    _, cb, cr, ch = chroma_hue(rgb)
    m = ch >= lo
    if m.sum() < 200:
        return None
    ang = np.arctan2(cr[m], cb[m])
    w = ch[m]
    mean = np.arctan2((np.sin(ang) * w).sum(), (np.cos(ang) * w).sum())
    deg = (np.degrees(mean) + 360) % 360
    return deg, float(ch[m].mean()), float(m.mean())


def rot_hi(rgb, delta_deg, lo=HI_LO, hi=HI_HI):
    """只把高彩区旋转 delta 度，中间用 smoothstep 过渡（避免硬边界）。"""
    y, cb, cr, ch = chroma_hue(rgb)
    t = np.clip((ch - lo) / (hi - lo), 0, 1)
    w = t * t * (3 - 2 * t)
    ang = np.radians(delta_deg) * w
    ca, sa = np.cos(ang), np.sin(ang)
    return Q.recombine(y, cb * ca - cr * sa, cb * sa + cr * ca)


def ang_diff(a, b):
    """a − b 折算到 (−180, 180]。"""
    return (a - b + 180.0) % 360.0 - 180.0


# ---------------------------------------------------------------------------
# 主峰带（band）路线
#
# 为什么要换掉「圆均值 + 全局旋转」：
#
#   05 页高彩直方图  128:13  142:25  158:20  172:5  188:4  202:4  218:8
#                    292:6  308:7  322:6
#   真实主峰在 142°，但尾巴（218 的 8% + 292~322 的 19%）把**加权圆均值**
#   拉到 168° → delta = 154° → 头发落到 **292°（青蓝）**，看着发青。
#   而 47 页本来就有 30% 的蓝是对的，一旋转全被推到橙红。
#
# 正确做法：**只搬主峰那一段，其余像素一个都不动。**
#   主峰段 = 从峰桶向两侧扩张、连续且 ≥ rel×峰高 的那一段。
#   段宽超过 `MAX_BAND_DEG` 说明整页摊平（31 页那种整页色调），直接放弃。
# ---------------------------------------------------------------------------

BAND_BINS = 24
BAND_REL = 0.4
MAX_BAND_DEG = 75.0
BAND_RAMP_DEG = 15.0


def hue_hist(rgb, lo=HI_LO, bins=BAND_BINS):
    """高彩像素的色相直方图（按彩度加权，归一化）。"""
    _, cb, cr, ch = chroma_hue(rgb)
    m = ch >= lo
    if m.sum() < 200:
        return None
    deg = (np.degrees(np.arctan2(cr[m], cb[m])) + 360.0) % 360.0
    h, _ = np.histogram(deg, bins=bins, range=(0, 360), weights=ch[m])
    s = h.sum()
    return h / s if s > 0 else None


def band_peak(hist, rel=BAND_REL, bins=BAND_BINS):
    """从最高桶向两侧扩张出连续的一段，返回 (中心角, 段宽角, 桶数)。

    扩张到 `hist[j] < rel * peak` 就停；最多各扩半圈（避免整圈都算一段）。
    """
    n = len(hist)
    p = int(np.argmax(hist))
    if hist[p] <= 0:
        return None
    thr = rel * hist[p]
    l = p
    for k in range(1, n // 2 + 1):
        j = (p - k) % n
        if hist[j] >= thr:
            l = j
        else:
            break
    r = p
    for k in range(1, n // 2 + 1):
        j = (p + k) % n
        if hist[j] >= thr:
            r = j
        else:
            break
    nb = ((r - l) % n) + 1
    step = 360.0 / n
    center = (p + 0.5) * step
    return center, nb * step, nb


def rot_band(rgb, delta_deg, center_deg, width_deg,
             ramp=BAND_RAMP_DEG, lo=HI_LO, hi=HI_HI):
    """只把「色相落在主峰带内 且 彩度够高」的像素旋转 delta 度。

    权重 = 彩度闸 × 色相闸：
      - 彩度闸：`lo..hi` 之间 smoothstep（低彩的皮肤/纸不进）；
      - 色相闸：带内距中心 ≤ width/2 − ramp 时 1，≥ width/2 时 0，中间 smoothstep。
    两道闸相乘，带外的像素**一点不动**（这是和旧版全局旋转的根本区别）。
    """
    y, cb, cr, ch = chroma_hue(rgb)
    t = np.clip((ch - lo) / (hi - lo), 0, 1)
    wc = t * t * (3 - 2 * t)

    deg = (np.degrees(np.arctan2(cr, cb)) + 360.0) % 360.0
    dc = np.abs((deg - center_deg + 180.0) % 360.0 - 180.0)   # 到带中心的圆距
    half = width_deg * 0.5
    if ramp <= 0:
        wh = (dc <= half).astype(np.float32)
    else:
        u = np.clip((half - dc) / ramp, 0, 1)
        wh = u * u * (3 - 2 * u)

    ang = np.radians(delta_deg) * (wc * wh)
    ca, sa = np.cos(ang), np.sin(ang)
    return Q.recombine(y, cb * ca - cr * sa, cb * sa + cr * ca)


def skin_chroma(rgb, lo=0.05, hi=HI_LO):
    """中彩带（肤色所在）的平均彩度 —— 用来核对「皮肤没被带偏」。"""
    _, _, _, ch = chroma_hue(rgb)
    m = (ch >= lo) & (ch < hi)
    return float(ch[m].mean()) if m.sum() > 200 else 0.0


def hair_skin_report(before, after, lo=HI_LO):
    """量「头发变了多少 / 皮肤动了没有」。

    不看坐标（裁图取样的坐标一错就全错，实测栽过），只按**色相 + 彩度**
    把像素分两类：
      - 皮肤：色相 110~175°（暖橙黄）、彩度 0.04~lo、亮度 > 0.5；
      - 头发：色相 110~175°、彩度 > lo。
    皮肤那类的 RGB 变化必须接近 0，头发那类必须真的变色 —— 两条都成立
    才算这次校准是"只动头发不动脸"。
    """
    y, cb, cr, ch = chroma_hue(before)
    deg = (np.degrees(np.arctan2(cr, cb)) + 360.0) % 360.0
    warm = (deg > 110) & (deg < 175)
    msk = warm & (ch > 0.04) & (ch < lo) & (y > 0.5)
    mhr = warm & (ch > lo)
    d = np.abs(after.astype(np.int16) - before.astype(np.int16))
    r = dict(skin_n=int(msk.sum()), hair_n=int(mhr.sum()))
    if msk.sum() > 200:
        r["skin_d"] = float(d[msk].mean())
        r["skin_big"] = float((d[msk].max(axis=1) > 10).mean())
        r["skin_before"] = before[msk].reshape(-1, 3).mean(axis=0)
        r["skin_after"] = after[msk].reshape(-1, 3).mean(axis=0)
    if mhr.sum() > 200:
        r["hair_before"] = before[mhr].reshape(-1, 3).mean(axis=0)
        r["hair_after"] = after[mhr].reshape(-1, 3).mean(axis=0)
    return r


def ref_chroma_vec(rgb, lo=HI_LO):
    """彩页高彩像素的 (Cb, Cr) 均值 —— 就是「这本书的招牌色」的色度向量。

    只取向量均值（不做圆均值）：彩页高彩区是单峰的（这本 56% 都在 322°），
    向量均值给出的方向和幅度都对；多峰的书会退化成折中色，但幅度会被
    后续的 `max_ch` 限住，不会出妖色。
    """
    _, cb, cr, ch = chroma_hue(rgb)
    m = ch >= lo
    if m.sum() < 200:
        return None
    w = ch[m]
    return float((cb[m] * w).sum() / w.sum()), float((cr[m] * w).sum() / w.sum())


def paint_band(rgb, ref_cb, ref_cr, center_deg, width_deg,
               ramp=BAND_RAMP_DEG, lo=HI_LO, hi=HI_HI, max_ch=None):
    """把主峰带内的像素**直接涂成彩页的色度**，亮度保持原样。

    为什么不是「只转色相」：只转色相会保留模型自己的彩度。模型给头发
    0.18 的彩度、亮度 130，转到 322° 就是**饱和紫罗兰**；彩页浅蓝
    (137,176,228) 是亮度 170 / 彩度 0.158 的**高明度淡蓝**。
    同一色相下，亮度差 40 就足以让"淡蓝"变"紫罗兰"。

    所以这里只换色度向量 (Cb,Cr)、保留每个像素自己的 Y —— 发丝的高光
    和暗部（Y 的起伏）原样保留，颜色变成彩页的，等于给线稿上了一层
    彩页配好的赛璐璐底色。
    """
    y, cb, cr, ch = chroma_hue(rgb)
    t = np.clip((ch - lo) / (hi - lo), 0, 1)
    wc = t * t * (3 - 2 * t)
    if width_deg is None:
        # 全高彩区统一涂（页面级已判定过「这一页整体偏暖」）。
        # 逐像素色相带会在一撮头发内部留下「带外橙 / 带内蓝」的渐变，
        # 那一撮头发就花了；整片统一涂没有这个问题。
        w = wc
    else:
        deg = (np.degrees(np.arctan2(cr, cb)) + 360.0) % 360.0
        dc = np.abs((deg - center_deg + 180.0) % 360.0 - 180.0)
        half = width_deg * 0.5
        if ramp <= 0:
            wh = (dc <= half).astype(np.float32)
        else:
            u = np.clip((half - dc) / ramp, 0, 1)
            wh = u * u * (3 - 2 * u)
        w = wc * wh
    tcb, tcr = ref_cb, ref_cr
    if max_ch:
        m = np.hypot(tcb, tcr)
        if m > max_ch:
            tcb, tcr = tcb * max_ch / m, tcr * max_ch / m
    return Q.recombine(y, cb * (1 - w) + tcb * w, cr * (1 - w) + tcr * w)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--ref", default="01", help="彩页页名子串，逗号分隔")
    ap.add_argument("--cache", default="")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--pages", default="", help="只跑这些页（页名子串，逗号分隔）")
    ap.add_argument("--lo", type=float, default=HI_LO)
    ap.add_argument("--hi", type=float, default=HI_HI,
                    help="彩度闸的上沿。paint 模式要压窄（0.15）：闸太宽时"
                         "大部分发丝只被涂了一小半，看着发灰")
    ap.add_argument("--max-frac", type=float, default=MAX_HI_FRAC)
    ap.add_argument("--min-delta", type=float, default=MIN_DELTA_DEG)
    ap.add_argument("--max-band", type=float, default=MAX_BAND_DEG)
    ap.add_argument("--rel", type=float, default=BAND_REL)
    ap.add_argument("--mode", default="band",
                    choices=("band", "paint", "paintall", "mean"),
                    help="band=只转主峰段色相；paint=主峰段涂成彩页色度；"
                         "paintall=整页高彩区统一涂成彩页色度（无带内渐变）；"
                         "mean=旧版全局圆均值旋转")
    ap.add_argument("--max-ch", type=float, default=0.20,
                    help="paint 模式下彩页色度的彩度上限")
    ap.add_argument("--sheet", default="")
    ap.add_argument("--zoom", default="", help="单独放大这几页，逗号分隔")
    ap.add_argument("--cap", type=int, default=512)
    args = ap.parse_args()

    files = sorted(glob.glob(os.path.join(args.dir, "*")))
    files = [f for f in files if f.lower().endswith((".png", ".jpg", ".jpeg", ".webp"))]
    refs = [f for f in files if any(k in os.path.basename(f) for k in args.ref.split(","))]
    if not refs:
        raise SystemExit("找不到彩页")

    # ---- 彩页 → 目标色相（主峰，不是圆均值）----
    ref_hists = [hue_hist(Image.open(f).convert("RGB"), args.lo) for f in refs]
    ref_hists = [h for h in ref_hists if h is not None]
    if not ref_hists:
        raise SystemExit("彩页里没有高彩像素")
    ref_hist = np.mean(ref_hists, axis=0)
    bp = band_peak(ref_hist, args.rel)
    ref_hue = bp[0]
    ref_vecs = [ref_chroma_vec(Image.open(f).convert("RGB"), args.lo) for f in refs]
    ref_vecs = [v for v in ref_vecs if v]
    if not ref_vecs:
        raise SystemExit("彩页里没有高彩像素")
    ref_cb = float(np.mean([v[0] for v in ref_vecs]))
    ref_cr = float(np.mean([v[1] for v in ref_vecs]))
    # 彩页高彩区的平均 RGB —— 报告里拿它当"目标色"算距离
    rgb_acc, w_acc = np.zeros(3), 0.0
    for f in refs:
        a = np.asarray(Image.open(f).convert("RGB"), np.float32)
        _, _, _, ch = chroma_hue(a)
        m = ch >= args.lo
        if m.sum() < 200:
            continue
        w = ch[m]
        rgb_acc += (a[m] * w[:, None]).sum(0)
        w_acc += w.sum()
    ref_rgb = rgb_acc / max(w_acc, 1e-6)
    ref_stats = [hi_stats(Image.open(f).convert("RGB"), args.lo, HI_HI) for f in refs]
    ref_stats = [s for s in ref_stats if s]
    print("彩页 %d 张 %s" % (len(refs), [os.path.basename(r) for r in refs]))
    print("彩页主峰 %.0f°（段宽 %.0f°，占高彩 %.0f%%）  圆均值 %.0f°  平均彩度 %.3f"
          % (ref_hue, bp[1], 100 * ref_hist[int(ref_hue / (360.0 / BAND_BINS))],
             np.degrees(np.arctan2(np.sin(np.radians([s[0] for s in ref_stats])).mean(),
                                   np.cos(np.radians([s[0] for s in ref_stats])).mean())) % 360,
             np.mean([s[1] for s in ref_stats])))

    todo = [f for f in files if f not in refs]
    if args.pages:
        keys = args.pages.split(",")
        todo = [f for f in todo if any(k in os.path.basename(f) for k in keys)]
    if args.limit:
        todo = todo[:args.limit]
    print("待校准 %d 页" % len(todo))

    import onnxruntime as ort
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
    data = P.infer_all(sess, todo, args.cap, args.cache or None)

    rows = []
    for d in data:
        p = PC.prepare(d, 246 / 255.0)
        rgb, _ = PC.compose(p, "base", gray=d["gray"])
        hist = hue_hist(rgb, args.lo)
        rec = dict(name=d["name"], src=Image.open(
            os.path.join(args.dir, d["name"])).convert("RGB"),
            base=Image.fromarray(rgb, "RGB"), out=None,
            hue=None, frac=None, delta=None, applied=False, why="")
        if hist is None:
            rec["why"] = "高彩太少"
            rows.append(rec)
            continue
        st = hi_stats(rgb, args.lo, HI_HI)
        frac = st[2] if st else 0.0
        b = band_peak(hist, args.rel)
        peak, width, nb = b
        delta = ang_diff(ref_hue, peak)
        rec.update(hue=peak, width=width, frac=frac, delta=delta,
                   chmean=st[1] if st else 0.0)
        if frac > args.max_frac:
            rec["why"] = "整页色调 %.0f%%>%.0f%%" % (100 * frac, 100 * args.max_frac)
        elif width > args.max_band:
            rec["why"] = "主峰段太宽 %.0f°>%.0f°" % (width, args.max_band)
        elif abs(delta) < args.min_delta:
            rec["why"] = "色差只有 %.0f°" % delta
        else:
            rec["applied"] = True
            if args.mode == "band":
                out = rot_band(rgb, delta, peak, width, lo=args.lo, hi=args.hi)
            elif args.mode == "paint":
                out = paint_band(rgb, ref_cb, ref_cr, peak, width,
                                 lo=args.lo, hi=args.hi, max_ch=args.max_ch)
            elif args.mode == "paintall":
                out = paint_band(rgb, ref_cb, ref_cr, peak, None,
                                 lo=args.lo, hi=args.hi, max_ch=args.max_ch)
            else:
                out = rot_hi(rgb, ang_diff(ref_hue, st[0]), args.lo, HI_HI)
            rec["out"] = Image.fromarray(out, "RGB")
            # 皮肤有没有被带偏：中彩带平均彩度前后比
            rec["skin"] = (skin_chroma(rgb), skin_chroma(out))
            rec["rep"] = hair_skin_report(rgb, np.asarray(out))
        rows.append(rec)

    print()
    print("%-12s %7s %7s %8s %8s %6s  %s"
          % ("页", "高彩%", "主峰", "段宽", "delta", "动作", "备注"))
    for r in rows:
        if r["hue"] is None:
            print("%-12s %7s %7s %8s %8s %6s  %s"
                  % (r["name"][:12], "-", "-", "-", "-", "跳过", r["why"]))
            continue
        print("%-12s %6.1f%% %6.0f° %7.0f° %7.0f° %6s  %s"
              % (r["name"][:12], 100 * r["frac"], r["hue"], r["width"], r["delta"],
                 "转" if r["applied"] else "不动", r["why"]))
    n = len(rows)
    na = sum(1 for r in rows if r["applied"])
    print("触发 %d / %d 页（%.0f%%）" % (na, n, 100.0 * na / max(n, 1)))
    sk = [r for r in rows if r.get("skin")]
    if sk:
        print("皮肤中彩带彩度 前→后：" + "  ".join(
            "%s %.3f→%.3f" % (r["name"][:6], r["skin"][0], r["skin"][1]) for r in sk[:8]))

    rp = [r for r in rows if r.get("rep") and "skin_d" in r["rep"]]
    if rp:
        print()
        print("%-10s %8s %8s %9s %9s %9s"
              % ("页", "皮肤Δ", "皮肤>10", "头发前RGB", "头发后RGB", "到彩页色距"))
        for r in rp:
            g = r["rep"]
            hb = g.get("hair_before")
            ha = g.get("hair_after")
            dist = "-"
            if ha is not None:
                dist = "%.0f" % float(np.linalg.norm(ha - ref_rgb))
            print("%-10s %8.1f %7.1f%% %9s %9s %9s"
                  % (r["name"][:10], g["skin_d"], 100 * g["skin_big"],
                     "%d,%d,%d" % tuple(hb.astype(int)) if hb is not None else "-",
                     "%d,%d,%d" % tuple(ha.astype(int)) if ha is not None else "-",
                     dist))

    if args.zoom:
        for r in rows:
            if not any(k in r["name"] for k in args.zoom.split(",")):
                continue
            tiles = [r["src"], r["base"], r["out"] or r["base"]]
            w, h = tiles[0].size
            sh = Image.new("RGB", (w * 3 + 16, h), "white")
            for j, t in enumerate(tiles):
                sh.paste(t, (j * (w + 8), 0))
            fp = os.path.join("tools/bench_out",
                              "h%s_%s.png" % (args.mode[0], r["name"].split(".")[0]))
            sh.save(fp)
            print("放大图 %s（原图 / 现状 / 主峰校准）" % fp)

    if args.sheet:
        use = [r for r in rows if r["applied"]][:12] or rows[:12]
        cell = 300
        sheet = Image.new("RGB", (cell * 3, cell * len(use)), "white")
        for i, r in enumerate(use):
            for j, im in enumerate((r["src"], r["base"], r["out"] or r["base"])):
                t = im.copy()
                t.thumbnail((cell, cell), Image.LANCZOS)
                sheet.paste(t, (j * cell, i * cell))
        sheet.save(args.sheet + ".png")
        print("对比图 %s.png（每行：原图 / 现状 / 彩页校准）" % args.sheet)


if __name__ == "__main__":
    main()
