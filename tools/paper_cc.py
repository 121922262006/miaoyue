#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""纸白保护：用**空间连通性**分开「纸」和「纯白皮肤」。

## 为什么前面的路都死了

现状 `k = 1 − smoothstep(0.95, 1.0, Y)`：纯白填充的皮肤在数值上就是纸（都是 255），
于是大面积纯白页整页被抹平（实测只剩 19% 彩度）。

试过的两条补救：

1. **按本页 p99 自适应 `PAPER_LO`** —— 数字线稿 p99 = 255，阈值抬到 0.98 后
   纸和皮肤一起逃出保护 → 纸被染色。纸和皮肤**同值**，亮度维上无解。
2. **彩度感知** `paper = 1 − pw·(1 − keep(C))` —— 数字线稿上 retain 0.242→0.386，
   看着不错；但搬到真扫描页上，模型在纸上涂的彩度（纸环 0.048~0.076）
   跟脸上一个量级（0.016~0.024 的几倍），阈值一放纸就整片泛粉
   （见 `bench_out/cmp_paper_20.png` 第 3 列）。
   **逐像素彩度阈值分不开纸和脸**，这条路作废。

## 剩下的那一维：位置

漫画页的纸是**从页边连通**的一大片；皮肤/白衬衫是**被线条围住**的封闭块。
亮度一样、彩度一样，但**连通性不一样**。所以：

    white  = Y >= 246                    # 候选"白"
    paper  = 与图像边界相连通的 white 分量   # 纸
    k      = 0        if paper            # 纸：削干净
             1        if white & ~paper   # 被围住的纯白：皮肤/衣服，不削
             1 − smoothstep(lo,1,Y)  else # 其余：保持现状

## 实现上的三个坑

- **纯 Python BFS 在 2.5M 像素上要几秒**。降到 1/8 分辨率跑（135×298 = 40k），
  用 **min 池化**下采样（任何子像素非白 → 非白）→ 线条被加粗 8 倍，
  断口被补上，**渗透风险反而更低**。
- 上采样用 max（膨胀 8px）会让纸多吃一圈，所以最后要 `& white` 收回来。
- 网点纸（纸本身是灰的）不在 `white` 里，走原来的亮度阈值，行为不变。

## 指标

- `retain`   最终彩度 / 纸白前彩度。整页口径，纯白页上会被"纸本来就该削"压低，
  所以**不能单独看**。
- `纸环`     外圈 5% 边框亮平像素的平均彩度。**越低越好**（纸削干净了没）。
- `enclosed` 被围住的纯白像素（= 皮肤/白衬衫）的平均彩度。**越高越好**。
  这个才是这轮真正要救的东西，`retain` 救不动的时候看它。
- `paper`    Y>235 像素平均彩度。老指标，纯白页上会把脸算成纸，仅作参考。

## 用法

    python tools/paper_cc.py --dir tools/test_book --cache tools/pc_digital.npz
    python tools/paper_cc.py --dir tools/real_book/pages --cache tools/pc_real.npz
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
import paper_eval as P  # noqa: E402

# (标签, mode, cLo, cHi)。cHi=None = 不按彩度取舍（被围住的纯白全放过）
#
# 彩度阈值为什么这么小：模型在纯白线稿上给的颜色本身就淡 ——
# 实测脸区（导向滤波后）彩度 0.016~0.024，而纸只有 0.003 左右（±0.5 口径）。
# 差 8 倍，所以这里卡在中间；真扫描页上模型给纸涂到 0.048~0.076，
# 那边靠"几乎没有被围住的白"（0.5%）来兜底，不靠这个阈值。
VARIANTS = [
    ("A 现状（只看亮度）", "base", None, None, None),
    ("B 连通域·不分彩度", "cc", None, None, None),
    ("C 连通域+彩度 0.003/0.008", "cc", 0.003, 0.008, None),
    ("D 连通域+彩度 0.005/0.012", "cc", 0.005, 0.012, None),
    ("E 连通域+彩度 0.008/0.018", "cc", 0.008, 0.018, None),
    ("F 不削纸白（k=1）", "none", None, None, None),
    ("G 自适应 ×1.2/×3", "cc", None, None, (1.2, 3.0)),
    ("H 自适应 ×3/×8", "cc", None, None, (3.0, 8.0)),
    ("I 自适应 ×10/×25", "cc", None, None, (10.0, 25.0)),
    ("J 自适应 ×6/×15", "cc", None, None, (6.0, 15.0)),
    ("K 开关+彩度 0.004/0.010", "gate", 0.004, 0.010, None),
    ("L 开关+彩度 0.003/0.008", "gate", 0.003, 0.008, None),
    ("M 开关+不分彩度", "gate", None, None, None),
]

# 页面级开关：只有"大面积纯白 + 纸本身几乎无色"的页才启用连通域纸白。
# 这是数字线稿 / webtoon 的指纹 —— 整页 85%+ 纯白，纸的彩度接近 0。
# 真扫描页 white 只有 0.36~0.68（网点灰把纯白吃掉了），一律不启用：
# 那边现状本来就工作正常，硬改只会让气泡/高光染色（实测亮平区涨 31%）。
GATE_WHITE = 0.80
GATE_PAPER_C = 0.010


def min_pool(a, f):
    """f×f 取 min 下采样。min 而不是 mean：线条不会被平均成灰而消失。"""
    h, w = a.shape
    h2, w2 = h // f * f, w // f * f
    return a[:h2, :w2].reshape(h2 // f, f, w2 // f, f).min(axis=(1, 3))


def dilate4(m):
    """4 邻域膨胀一格（numpy roll，无 scipy）。"""
    o = m.copy()
    o[1:, :] |= m[:-1, :]
    o[:-1, :] |= m[1:, :]
    o[:, 1:] |= m[:, :-1]
    o[:, :-1] |= m[:, 1:]
    return o


def erode3(m):
    """3×3 腐蚀，尺寸不变。★ `min_pool(m,3)` 是下采样、尺寸缩 3 倍，不能当腐蚀用。"""
    p = np.pad(m, 1, constant_values=False)
    h, w = m.shape
    o = m.copy()
    for dy in (-1, 0, 1):
        for dx in (-1, 0, 1):
            o &= p[1 + dy:1 + dy + h, 1 + dx:1 + dx + w]
    return o


def dilate3(m):
    """3×3 膨胀，尺寸不变。"""
    p = np.pad(m, 1, constant_values=False)
    h, w = m.shape
    o = m.copy()
    for dy in (-1, 0, 1):
        for dx in (-1, 0, 1):
            o |= p[1 + dy:1 + dy + h, 1 + dx:1 + dx + w]
    return o


def paper_cc(y, thr=246 / 255.0, down=4, min_frac=0.0008):
    """从图像四边在 `y >= thr` 里做连通扩散，返回 (纸掩膜, 被围住的纯白掩膜)。

    只在 1/down 分辨率上跑，再上采样回全分辨率。

    ★ `enclosed` 必须过**面积门限**，否则网点纸会整片泛色：
      网点之间的白点直径只有 2~6 px，在 1/down 网格里只要格子含网点就断开，
      于是每个白点都被当成"被线条围住的内容" → 保住颜色 → 纸环彩度涨 3 倍
      （真书 31 页实测 0.0138→0.0341）。所以先对"未连通的白"做一次 3×3 腐蚀
      （1/down 网格上 = 全分辨率 3*down 见方全白才留），把碎白点干掉，
      再膨胀回来 —— 留下来的才是真·皮肤/白衬衫。
    """
    white = y >= thr
    if not white.any():
        z = np.zeros_like(white)
        return z, z
    w8 = min_pool(white, down)
    h8, w8n = w8.shape
    seed = np.zeros_like(w8)
    seed[0, :] = seed[-1, :] = True
    seed[:, 0] = seed[:, -1] = True
    m = seed & w8
    if not m.any():
        return np.zeros_like(white), np.zeros_like(white)
    # 膨胀到不再变化为止；上限给足（对角线长度）
    for _ in range(h8 + w8n):
        n = dilate4(m) & w8
        if np.array_equal(n, m):
            break
        m = n

    # 被围住的白：面积过滤（3×3 开运算 = 腐蚀再膨胀，去掉碎白点）
    en = w8 & ~m
    if en.any():
        en = dilate3(erode3(en)) & w8 & ~m
        if en.mean() < min_frac:          # 全页都是碎白点（网点纸）→ 一个都不算
            en[:] = False

    def up(mask):
        r = np.repeat(np.repeat(mask, down, axis=0), down, axis=1)
        o = np.zeros_like(white)
        o[:r.shape[0], :r.shape[1]] = r
        return o & white

    return up(m), up(en)


def smoothstep(t):
    t = np.clip(t, 0, 1)
    return t * t * (3 - 2 * t)


def paper_k_base(y, lo=L.PAPER_LO):
    """现状：只看亮度。`base` 分支必须走这里 —— 别用 paper_k_cc 传空 cc，
    那样 `k[white & ~cc] = 1.0` 会把纯白全放过，等于"没有纸白保护"。"""
    pw = smoothstep((y - lo) / (1.0 - lo))
    return 1.0 - pw


def paper_k_cc(y, cc, en, c, lo=L.PAPER_LO, c_lo=None, c_hi=None,
               paper_c=None, auto=None):
    """连通域版纸白系数。

    两级判据，**作用域不同**：
    - 连通性（`cc`/`en`）圈范围 —— 只有它能分开"纸"和"纯白皮肤"（同亮度）；
    - 彩度（`c`，纸白前的值）定取舍 —— 只在 `en` 内部起作用，用来踢掉
      "被分格边框/桌椅线条围住的空白纸"（模型在纸上涂得淡，C 小 → 照旧削）。

    单靠连通性不行：漫画页的**分格边框、桌椅**也会把格子内的空白纸围起来，
    那些纸会被当成内容放过 → 整格背景泛色（`bench_out/zf_01.png` 第 3 列）。
    单靠彩度也不行：真扫描页上模型在纸上涂的彩度跟脸一个量级。

    `auto=(lo_mul, hi_mul)` 时阈值跟着**本页纸的彩度**（`paper_c`）走，而不是写死：
    - 干净的页（纸 C≈0.0006）→ 阈值落到下限 0.0015/0.006，皮肤 0.03 轻松过线；
    - 模型给整页都上色的页（纸 C≈0.017）→ 阈值抬到 0.025/0.068，皮肤过不了线，
      **自动退化成现状**（保守，宁可不加色也不把纸染脏）；
    - 真扫描页（纸 C≈0.05~0.08）→ 阈值高到没有像素过线，整个机制静默关闭。
    """
    k = paper_k_base(y, lo)
    k[cc] = 0.0                      # 边界连通的纸：削干净
    if auto is not None:
        pc = 0.0 if paper_c is None else paper_c
        c_lo = max(pc * auto[0], 0.0015)
        c_hi = max(pc * auto[1], 0.0060)
    if c_hi is None:
        k[en] = 1.0                  # 不分彩度：被围住的纯白全放过
    else:
        keep = smoothstep((c - c_lo) / (c_hi - c_lo))
        k[en] = np.maximum(k[en], keep[en])   # 只升不降，绝不比现状更削
    return k


def gate_on(p, w_thr=GATE_WHITE, c_thr=GATE_PAPER_C):
    """页面级开关。返回 (是否启用, white_frac, paper_c)。"""
    wf = float(p["white"].mean())
    return (wf > w_thr and p["paper_c"] < c_thr), wf, p["paper_c"]


def prepare(d, thr=246 / 255.0, down=4):
    """导向滤波 + 连通域，一次算好给所有变体复用（两个都是贵的）。"""
    y = d["y"]
    cb = F.fast_guided(y, d["cbl"], d["gl"], L.GUIDE_R, 0, L.GUIDE_EPS)
    cr = F.fast_guided(y, d["crl"], d["gl"], L.GUIDE_R, 0, L.GUIDE_EPS)
    cc, en = paper_cc(y, thr, down=down)
    pre = np.hypot(cb, cr)
    # 本页"纸"的彩度水平：自适应阈值的锚。p50 比 mean 稳（cc 里混进几个亮点也不怕）
    paper_c = float(np.median(pre[cc])) if cc.sum() > 100 else 0.0
    return dict(y=y, cb=cb, cr=cr, pre=pre, cc=cc, en=en, paper_c=paper_c,
                white=(y >= thr))


def compose(p, mode="cc", c_lo=None, c_hi=None, gray=None, with_line=True, auto=None):
    """按指定变体合成 RGB。返回 (rgb, k)。"""
    y = p["y"]
    cb = p["cb"].copy()
    cr = p["cr"].copy()
    if mode == "base":
        k = paper_k_base(y)
    elif mode == "none":
        k = np.ones_like(y)
    elif mode == "gate":
        on, _, _ = gate_on(p)
        k = (paper_k_cc(y, p["cc"], p["en"], p["pre"], c_lo=c_lo, c_hi=c_hi,
                        paper_c=p["paper_c"], auto=auto)
             if on else paper_k_base(y))
    else:
        k = paper_k_cc(y, p["cc"], p["en"], p["pre"],
                       c_lo=c_lo, c_hi=c_hi, paper_c=p.get("paper_c"), auto=auto)
    cb *= k
    cr *= k
    if with_line and gray is not None:
        kl = L.line_k(gray * 255.0)
        cb *= kl
        cr *= kl
    return Q.recombine(y, cb, cr), k


def enclosed_chroma(rgb, en):
    """被围住的纯白像素（皮肤/白衬衫）的平均彩度。这才是这轮要救的。"""
    a = np.asarray(rgb, np.float32) / 255.0
    _, cb, cr = C.ycc(a)
    c = np.hypot(cb, cr)
    return float(c[en].mean()) if en.sum() > 500 else float("nan")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--cache", default="")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--names", default="", help="逗号分隔的页名（含子串即命中），如 05,13,20")
    ap.add_argument("--sheet", default="", help="出对比图的输出路径前缀")
    ap.add_argument("--down", type=int, default=4, help="连通域下采样倍数（越小越准越慢）")
    ap.add_argument("--best", type=int, default=3, help="逐页表和对比图用哪个变体（VARIANTS 下标）")
    args = ap.parse_args()

    files = sorted(glob.glob(os.path.join(args.dir, "*")))
    files = [f for f in files if f.lower().endswith((".png", ".jpg", ".jpeg", ".webp"))]
    if args.names:
        keys = [s.strip() for s in args.names.split(",") if s.strip()]
        files = [f for f in files
                 if any(k in os.path.basename(f) for k in keys)]
    if args.limit:
        files = files[:args.limit]
    if not files:
        raise SystemExit("没有样本: %s" % args.dir)

    import onnxruntime as ort
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
    print("样本 %d 页  %s" % (len(files), args.dir), flush=True)
    data = P.infer_all(sess, files, args.cap, args.cache or None)

    rows = []
    for d in data:
        p = prepare(d, 246 / 255.0, down=args.down)
        white = d["y"] >= 246 / 255.0
        r = dict(name=d["name"], white=float(white.mean()),
                 pcov=float(p["cc"].sum() / max(white.sum(), 1)),
                 enfrac=float(p["en"].mean()),
                 gate=gate_on(p)[0], paper_c=p["paper_c"],
                 src=Image.open(os.path.join(args.dir, d["name"])).convert("RGB"))
        r["v"] = {}
        bright = d["gray"] > 235 / 255.0
        for label, mode, clo, chi, auto in VARIANTS:
            rgb, k = compose(p, mode, clo, chi, gray=d["gray"], auto=auto)
            c = np.hypot(*C.ycc(np.asarray(rgb, np.float32) / 255.0)[1:])
            r["v"][label] = dict(
                rgb=Image.fromarray(rgb, "RGB"),
                ret=float(c.mean() / max(p["pre"].mean(), 1e-6)),
                ring=P.paper_ring(rgb, d["gray"]),
                enc=enclosed_chroma(rgb, p["en"]),
                meanC=float(c.mean()),
                # 全页亮平区彩度：能抓到"格子内空白纸被染色"（纸环只看外圈，抓不到）
                brightC=float(c[bright].mean()),
            )
        rows.append(r)

    names = [v[0] for v in VARIANTS]
    print()
    print("%-26s %7s %8s %9s %8s %8s" % (
        "变体", "retain", "纸环", "enclosed", "亮平区", "meanC"))
    for nm in names:
        vals = [r["v"][nm] for r in rows]
        def av(f):
            v = [x[f] for x in vals if not np.isnan(x[f])]
            return sum(v) / len(v) if v else float("nan")
        print("%-26s %7.3f %8.4f %9.4f %8.4f %8.4f" % (
            nm, av("ret"), av("ring"), av("enc"), av("brightC"), av("meanC")))
    print("（纸环/亮平区要**降**=纸削干净；enclosed 要**升**=皮肤/白衣服颜色保住。"
          "亮平区是「全页 Y>235」口径，能抓到格子内空白纸被染色，纸环只看外圈抓不到）")

    print()
    print("逐页（现状 → %s）：" % names[args.best])
    print("%-22s %14s %16s %7s %7s %6s %5s" % (
        "页", "retain", "enclosed", "纸环", "白占比", "纸C", "开关"))
    for r in rows:
        a = r["v"][names[0]]
        b = r["v"][names[args.best]]
        print("%-22s %6.3f→%6.3f %7.4f→%7.4f %7.4f %7.3f %6.4f %5s" % (
            r["name"][:22], a["ret"], b["ret"], a["enc"], b["enc"],
            b["ring"], r["white"], r["paper_c"], "开" if r["gate"] else "关"))

    if args.sheet:
        cell = 300
        tiles = []
        for r in rows:
            for im in (r["src"], r["v"][names[0]]["rgb"], r["v"][names[args.best]]["rgb"]):
                t = im.copy()
                t.thumbnail((cell, cell), Image.LANCZOS)
                tiles.append(t)
        cols = 3
        cw = max(t.width for t in tiles)
        chh = max(t.height for t in tiles)
        sheet = Image.new("RGB", (cw * cols, chh * len(rows)), "white")
        for i, t in enumerate(tiles):
            sheet.paste(t, ((i % cols) * cw, (i // cols) * chh))
        sheet.save(args.sheet + ".png")
        print("对比图 %s.png（每行：原图 / 现状 / %s）" % (args.sheet, names[args.best]))


if __name__ == "__main__":
    main()
