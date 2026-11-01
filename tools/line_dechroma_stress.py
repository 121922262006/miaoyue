# -*- coding: utf-8 -*-
"""线条去色的**多形态**验证（0.13.49）。

分两轨，因为"有没有效果"和"有没有副作用"要用两种不同的证据：

## A 轨：受控结构页（18 种，`tools/gen_stress_pages.py`）

每种结构页都带**精确线掩码**，于是可以算两个硬指标：

    decolor = 1 − 上色后线上彩度 / 上色前线上彩度      （线被削掉多少，越高越好）
    keep    = 上色后平涂彩度   / 上色前平涂彩度        （平涂保住多少，应 ≈ 1）

色度不用模型，用**合成的平滑色场**（4×6 随机高饱和色块双三次放大）——
这样"模型给什么色"就变成常量，测到的差异只来自后处理本身。
这是**最坏情况**：色场在线上也有色，正好模拟"模型把线也涂了色"。

## B 轨：真页 + 造图（27 张，模型真推理）

`tools/real_samples`（20 张：高清 8 / 低清 8 / 条漫 4）+ `tools/real_samples_gen`（7 张）。
量 `bleed`（暗部彩度）/ `paper`（纸白彩度）/ `edgeAlign` / `meanC`。
真页没有线掩码，所以**不算 decolor/keep** —— 只有聚合指标 + 看图。

## 用法

    python tools/line_dechroma_stress.py            # 两轨都跑
    python tools/line_dechroma_stress.py --only a   # 只跑受控轨
    python tools/line_dechroma_stress.py --sheet    # 额外出对比图
"""
import argparse
import colorsys
import glob
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import colorize_quality_eval as Q  # noqa: E402
import fast_guided_check as F  # noqa: E402
import gen_stress_pages as G  # noqa: E402
import line_dechroma_eval as L  # noqa: E402

SHOTS = os.path.join(HERE, "..", "docs", "screenshots")


# ───────────────────────── 公共 ─────────────────────────

def post(y_full, cbl, crl, gl, with_line, bw, size):
    """完整后处理：导向滤波 → 纸白保护 →（可选）线条去色 → YCbCr 重组。"""
    cb = F.fast_guided(y_full, cbl, gl, L.GUIDE_R, 0, L.GUIDE_EPS)
    cr = F.fast_guided(y_full, crl, gl, L.GUIDE_R, 0, L.GUIDE_EPS)
    cb, cr = Q.paper_protect(y_full, cb, cr, lo=L.PAPER_LO)
    if with_line:
        k = L.line_k(Q.luma(bw))
        cb = cb * k
        cr = cr * k
    return Q.recombine(y_full, cb, cr)


def chroma_of(rgb):
    a = np.asarray(rgb, dtype=np.float32) / 255.0
    _, cb, cr = C.ycc(a)
    return np.hypot(cb, cr)


def color_field(tw, th, seed):
    """合成"模型输出"：4×6 个高饱和色块，双三次放大成平滑色场。"""
    rnd = np.random.RandomState(seed)
    gh, gw = 4, 6
    px = np.zeros((gh, gw, 3), np.float32)
    for r in range(gh):
        for c in range(gw):
            h = rnd.uniform(0, 1)
            s = rnd.uniform(0.55, 0.95)
            v = rnd.uniform(0.75, 1.0)
            px[r, c] = colorsys.hsv_to_rgb(h, s, v)
    img = Image.fromarray((px * 255).astype(np.uint8), "RGB")
    return img.resize((tw, th), Image.BICUBIC)


# ───────────────────────── A 轨 ─────────────────────────

def track_a(cap, sheet=False):
    print("=" * 104)
    print("A 轨：18 种受控结构页（合成色场，精确线掩码）")
    print("=" * 104)
    print("%-14s %-20s %6s %8s %8s %8s %8s %7s" % (
        "结构", "说明", "线占比", "线前", "线后", "残色线%", "decolor", "keep"))
    rows = []
    shots = []
    for i, (name, desc, _) in enumerate(G.KINDS):
        g, mask = G.build(name)
        bw = g.convert("RGB")          # Q.luma / ycc_planes 要三通道
        inp, (tw, th) = C.prep(g, cap)
        y_full, _, _ = Q.ycc_planes(bw, Image.new("RGB", (tw, th)), bw.size)
        gl = np.asarray(g.resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        small = color_field(tw, th, 100 + i)
        _, cbl, crl = C.ycc(np.asarray(small, np.float32))
        cbl, crl = cbl / 255.0, crl / 255.0

        ra = post(y_full, cbl, crl, gl, False, bw, bw.size)
        rc = post(y_full, cbl, crl, gl, True, bw, bw.size)
        ca, cc = chroma_of(ra), chroma_of(rc)
        shots.append((name, desc, bw, Image.fromarray(ra), Image.fromarray(rc)))

        if mask.sum() < 200 or (~mask).sum() < 200:
            print("%-14s %-20s %5.1f%%  （线或平涂太少，跳过）" % (name, desc, 100 * mask.mean()))
            continue

        # ★ 只在"基线仍然带色的线像素"上算 decolor。
        #   纯黑线（Y<60）在暗部抑制那一步就已经归零了，把它们算进分母会把
        #   decolor 稀释成一个没有意义的数（k02 只有 12% 就是这么来的）。
        tinted = mask & (ca > 0.05)
        la = float(ca[mask].mean())
        lc = float(cc[mask].mean())
        fa = float(ca[~mask].mean())
        fc = float(cc[~mask].mean())
        dec = 1 - float(cc[tinted].mean()) / float(ca[tinted].mean()) if tinted.sum() > 200 else float("nan")
        keep = fc / fa if fa > 1e-6 else float("nan")
        rows.append((name, desc, mask.mean(), dec, keep, tinted.sum() / max(mask.sum(), 1)))
        print("%-14s %-20s %5.1f%% %8.3f %8.3f %7.1f%% %7.1f%% %6.1f%%" % (
            name, desc, 100 * mask.mean(), la, lc, 100 * tinted.sum() / mask.sum(),
            100 * dec if dec == dec else -1, 100 * keep))

    ok = [r for r in rows if r[3] == r[3]]
    print("-" * 104)
    print("平均：decolor %.1f%%（只看原本还带色的线像素）、keep %.1f%%（平涂保住）" % (
        100 * np.mean([r[3] for r in ok]), 100 * np.mean([r[4] for r in ok])))
    bad = [r for r in ok if r[3] < 0.5]
    if bad:
        print("⚠ decolor < 50%%：%s" % "、".join("%s(%.0f%%)" % (r[0], 100 * r[3]) for r in bad))
    warn = [r for r in ok if r[4] < 0.85]
    if warn:
        print("⚠ keep < 85%%：%s" % "、".join("%s(%.0f%%)" % (r[0], 100 * r[4]) for r in warn))

    if sheet:
        sheet_a(shots)
    return rows


def sweep_a(cap):
    """18 种结构 × 6 档阈值：降阈值会不会误伤网点/排线的填充？"""
    print()
    print("=" * 104)
    print("A 轨扫描：阈值越激进，'线去掉更多'还是'平涂开始掉色'？")
    print("=" * 104)
    data = []
    for i, (name, desc, _) in enumerate(G.KINDS):
        g, mask = G.build(name)
        bw = g.convert("RGB")
        _, (tw, th) = C.prep(g, cap)
        y_full, _, _ = Q.ycc_planes(bw, Image.new("RGB", (tw, th)), bw.size)
        gl = np.asarray(g.resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        _, cbl, crl = C.ycc(np.asarray(color_field(tw, th, 100 + i), np.float32))
        if mask.sum() < 200 or (~mask).sum() < 200:
            continue
        data.append((name, mask, y_full, gl, cbl / 255.0, crl / 255.0, bw))

    # 基线（不去色）必须先**逐页**算好 —— 之前在 settings 循环里赋值，
    # 结果 base 永远停在最后一页，keep 算出 66.7% 这种离谱数（踩过）。
    bases = [chroma_of(post_at(y, cb, cr, gl, bw, None))
             for _, _, y, gl, cb, cr, bw in data]

    print("%-20s %9s %9s %9s  %s" % ("阈值", "decolor", "keep", "最低keep", "最低的那一类"))
    for label, th in SETTINGS:
        if th is None:
            print("%-20s %9s %9s %9s  （基线）" % (label, "—", "—", "—"))
            continue
        decs, keeps, worst = [], [], ("", 9.9)
        for (name, mask, y_full, gl, cbl, crl, bw), base in zip(data, bases):
            c = chroma_of(post_at(y_full, cbl, crl, gl, bw, th))
            tinted = mask & (base > 0.05)
            if tinted.sum() > 200:
                decs.append(1 - float(c[tinted].mean()) / float(base[tinted].mean()))
            fa, fc = float(base[~mask].mean()), float(c[~mask].mean())
            if fa > 1e-6:
                k = fc / fa
                keeps.append(k)
                if k < worst[1]:
                    worst = (name, k)
        print("%-20s %8.1f%% %8.1f%% %8.1f%%  %s" % (
            label, 100 * np.mean(decs), 100 * np.mean(keeps), 100 * worst[1], worst[0]))


def sheet_a(shots):
    """9 行 × 6 列：每两行一种结构（原图 / 不去色 / 去色）—— 一行放两种结构。"""
    import line_dechroma_eval as L2
    cell, pad = 150, 6
    hh = int(cell * G.H / G.W)
    half = (len(shots) + 1) // 2
    rows = half
    W = pad + 6 * (cell + pad)
    Hh = 26 + rows * (hh + 18 + pad) + pad
    canvas = Image.new("RGB", (W, Hh), (26, 26, 28))
    dr = ImageDraw.Draw(canvas)
    f = L2._font(15)
    for k in range(half):
        for j in (0, 1):
            idx = k + j * half
            if idx >= len(shots):
                continue
            name, desc, bw, ra, rc = shots[idx]
            y = 26 + k * (hh + 18 + pad)
            dr.text((pad + j * 3 * (cell + pad), y - 20), "%s %s" % (name[1:3], desc),
                    fill=(200, 200, 200), font=f)
            for c, img in enumerate((bw, ra, rc)):
                x = pad + (j * 3 + c) * (cell + pad)
                canvas.paste(img.convert("RGB").resize((cell, hh), Image.LANCZOS), (x, y))
    p = os.path.join(SHOTS, "AI上色-线条去色-18种结构-0.13.49.jpg")
    canvas.save(p, quality=86, optimize=True)
    print("写入", p, canvas.size)


# ───────────────────────── B 轨 ─────────────────────────

# 阈值候选。`None` = 不做线条去色（基线）。
SETTINGS = [
    ("A 不去色（0.13.48）", None),
    ("30~90（更保守）", (30.0, 90.0)),
    ("20~60（现用）", (20.0, 60.0)),
    ("14~45", (14.0, 45.0)),
    ("10~40", (10.0, 40.0)),
    ("5~25", (5.0, 25.0)),
]


def line_k_at(lum, lo, hi):
    """`line_k` 的可调阈值版本（A 轨用模块常量，B 轨扫参用这个）。"""
    mean = Q.box_filter(lum, L.DET_R)
    d = np.clip(np.trunc(mean - lum), 0, 255)
    t = np.clip((d - lo) / (hi - lo), 0.0, 1.0)
    return 1.0 - t * t * (3.0 - 2.0 * t)


def post_at(y_full, cbl, crl, gl, bw, th):
    """按阈值 `th`（None = 不去色）跑一遍后处理。"""
    cb = F.fast_guided(y_full, cbl, gl, L.GUIDE_R, 0, L.GUIDE_EPS)
    cr = F.fast_guided(y_full, crl, gl, L.GUIDE_R, 0, L.GUIDE_EPS)
    cb, cr = Q.paper_protect(y_full, cb, cr, lo=L.PAPER_LO)
    if th is not None:
        k = line_k_at(Q.luma(bw), *th)
        cb = cb * k
        cr = cr * k
    return Q.recombine(y_full, cb, cr)


def track_b(sess, cap):
    print()
    print("=" * 104)
    print("B 轨：真页 + 造图（模型真推理），并扫线条去色的阈值")
    print("=" * 104)
    files = sorted(glob.glob(os.path.join(HERE, "real_samples", "*"))) + \
        sorted(glob.glob(os.path.join(HERE, "real_samples_gen", "*.png")))
    print("共 %d 张：real_samples %d + real_samples_gen %d" % (
        len(files),
        len(glob.glob(os.path.join(HERE, "real_samples", "*"))),
        len(glob.glob(os.path.join(HERE, "real_samples_gen", "*.png")))))

    # ① 先把每页的推理结果算一遍缓存下来（后处理很便宜，推理很贵）
    cache = []
    for i, f in enumerate(files):
        im = Image.open(f).convert("RGB")
        bw = Q.desaturate(im)
        inp, (tw, th) = C.prep(bw.convert("L"), cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        y_full, _, _ = Q.ycc_planes(bw, small, im.size)
        gl = np.asarray(bw.convert("L").resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        _, cbl, crl = C.ycc(np.asarray(small, np.float32))
        cache.append(dict(name=os.path.basename(f), size=im.size, bw=bw, y=y_full,
                          gl=gl, cbl=cbl / 255.0, crl=crl / 255.0))
        print("  推理 %2d/%d  %-18s %s" % (i + 1, len(files), os.path.basename(f)[:18], im.size),
              flush=True)

    # ② 基线色度（corr 的参照）
    refs = []
    for d in cache:
        rgb = post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], None)
        refs.append(np.hypot(*C.ycc(np.asarray(rgb, np.float32) / 255.0)[1:]))

    # ③ 逐阈值统计
    print()
    print("%-20s %8s %8s %9s %8s %8s %9s" % (
        "阈值", "bleed", "paper", "edgeAlign", "meanC", "corr", "meanC变化"))
    base = None
    for label, th in SETTINGS:
        ms = []
        for d, ref in zip(cache, refs):
            rgb = post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], th)
            ms.append(Q.metrics(rgb, d["bw"], ref_chroma=ref))
        n = len(ms)
        avg = {k: sum(m[k] for m in ms) / n for k in ms[0]}
        if th is None:
            base = avg
        print("%-20s %8.4f %8.4f %9.3f %8.4f %8.3f %8.1f%%" % (
            label, avg["bleed"], avg["paper"], avg["edgeAlign"], avg["meanC"],
            avg["corr"], 100 * (avg["meanC"] / base["meanC"] - 1) if base else 0))

    # ④ 逐页明细（现用阈值），看看有没有哪一类页掉队
    print()
    print("逐页（20~60）：%s" % ("-" * 76))
    print("%-18s %11s %8s %8s %8s %8s %7s" % (
        "页", "尺寸", "bleed前", "bleed后", "edge前", "edge后", "meanC"))
    for d, ref in zip(cache, refs):
        ma = Q.metrics(post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], None), d["bw"])
        mc = Q.metrics(post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], (20.0, 60.0)),
                       d["bw"], ref_chroma=ref)
        print("%-18s %11s %8.4f %8.4f %8.3f %8.3f %7.4f→%.4f" % (
            d["name"][:18], "%dx%d" % d["size"], ma["bleed"], mc["bleed"],
            ma["edgeAlign"], mc["edgeAlign"], ma["meanC"], mc["meanC"]))
    return cache, refs


PICK_NAMES = ["bw_action", "bw_shoujo", "bw_night", "bw_mecha", "bw_scenery",
              "bw_city", "bw_body", "hr_08", "lowres_08", "col_school",
              "col_water", "pastel_room"]


def load_picks(sess, cap):
    """只为对比图重跑选中的几页（避免整套 39 页重新推理）。"""
    files = []
    for n in PICK_NAMES:
        for d in ("real_samples", "real_samples_gen"):
            for ext in (".jpg", ".webp", ".png"):
                fp = os.path.join(HERE, d, n + ext)
                if os.path.exists(fp):
                    files.append(fp)
    cache = []
    for i, f in enumerate(files):
        im = Image.open(f).convert("RGB")
        bw = Q.desaturate(im)
        inp, (tw, th) = C.prep(bw.convert("L"), cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        y_full, _, _ = Q.ycc_planes(bw, small, im.size)
        gl = np.asarray(bw.convert("L").resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        _, cbl, crl = C.ycc(np.asarray(small, np.float32))
        cache.append(dict(name=os.path.basename(f), size=im.size, bw=bw, y=y_full,
                          gl=gl, cbl=cbl / 255.0, crl=crl / 255.0))
        print("  %2d/%d %s" % (i + 1, len(files), os.path.basename(f)), flush=True)
    return cache

def sheet_b_zoom(cache, n=4, cell=260):
    """挑 n 页，把**中央区域放大**做三列对比 —— 整页缩略图看不清线。"""
    import line_dechroma_eval as L2
    pad = 8
    sel = cache[:n]
    tiles = []
    for d in sel:
        ra = post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], None)
        rc = post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], (20.0, 60.0))
        w, h = d["bw"].size
        box = (int(w * 0.30), int(h * 0.30), int(w * 0.72), int(h * 0.72))
        hh = int(cell * (box[3] - box[1]) / (box[2] - box[0]))
        tiles.append((d["name"], [im.crop(box).resize((cell, hh), Image.LANCZOS)
                                  for im in (d["bw"], Image.fromarray(ra), Image.fromarray(rc))], hh))
    W = pad + 3 * (cell + pad)
    Hh = 26 + sum(t[2] + 22 for t in tiles) + pad
    canvas = Image.new("RGB", (W, Hh), (26, 26, 28))
    dr = ImageDraw.Draw(canvas)
    f = L2._font(16)
    heads = ["原图（黑白）", "不去色", "线条去色"]
    for c, htxt in enumerate(heads):
        dr.text((pad + c * (cell + pad), 6), htxt, fill=(225, 225, 225), font=f)
    y = 26
    for name, ims, hh in tiles:
        dr.text((pad, y), name, fill=(170, 170, 170), font=f)
        y += 20
        for c, im in enumerate(ims):
            canvas.paste(im.convert("RGB"), (pad + c * (cell + pad), y))
        y += hh + 22
    pth = os.path.join(SHOTS, "AI上色-线条去色-真页放大-0.13.49.jpg")
    canvas.save(pth, quality=86, optimize=True)
    print("写入", pth, canvas.size)

def sheet_b(cache, picks):
    """挑几张差异最大的真页，出「原图 / 不去色 / 去色」三列对比。"""
    import line_dechroma_eval as L2
    cell, pad = 210, 8
    sel = [d for d in cache if not picks or any(p in d["name"] for p in picks)]
    if not sel:
        return
    W = pad + 3 * (cell + pad)
    Hh = 8
    tiles = []
    for d in sel:
        ra = post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], None)
        rc = post_at(d["y"], d["cbl"], d["crl"], d["gl"], d["bw"], (20.0, 60.0))
        hh = int(cell * d["bw"].height / d["bw"].width)
        tiles.append((d["name"], d["bw"], Image.fromarray(ra), Image.fromarray(rc), hh))
    Hh = 24 + sum(t[4] + 20 for t in tiles) + pad
    canvas = Image.new("RGB", (W, Hh), (26, 26, 28))
    dr = ImageDraw.Draw(canvas)
    f = L2._font(15)
    y = 24
    for name, bw, ra, rc, hh in tiles:
        dr.text((pad, y - 18), name, fill=(205, 205, 205), font=f)
        for c, img in enumerate((bw, ra, rc)):
            canvas.paste(img.convert("RGB").resize((cell, hh), Image.LANCZOS),
                         (pad + c * (cell + pad), y))
        y += hh + 20
    p = os.path.join(SHOTS, "AI上色-线条去色-真页多样-0.13.49.jpg")
    canvas.save(p, quality=86, optimize=True)
    print("写入", p, canvas.size)


def sheet_inputs():
    """把所有输入页（真页 + 造图）缩略排一张，用来确认"种类够不够多"。"""
    import line_dechroma_eval as L2
    files = sorted(glob.glob(os.path.join(HERE, "real_samples", "*"))) + \
        sorted(glob.glob(os.path.join(HERE, "real_samples_gen", "*.png")))
    cols, cell = 8, 130
    hh = int(cell * 1216 / 832)
    rows = (len(files) + cols - 1) // cols
    W = 6 + cols * (cell + 6)
    Hh = 6 + rows * (hh + 20)
    canvas = Image.new("RGB", (W, Hh), (24, 24, 26))
    dr = ImageDraw.Draw(canvas)
    f = L2._font(11)
    for i, fp in enumerate(files):
        r, c = divmod(i, cols)
        im = Image.open(fp).convert("RGB")
        t = im.copy()
        t.thumbnail((cell, hh), Image.LANCZOS)
        x = 6 + c * (cell + 6)
        y = 6 + r * (hh + 20)
        canvas.paste(t, (x + (cell - t.width) // 2, y + (hh - t.height) // 2))
        dr.text((x, y + hh + 2), os.path.basename(fp).split(".")[0][:20],
                fill=(190, 190, 190), font=f)
    p = os.path.join(SHOTS, "AI上色-输入样本总览-0.13.49.jpg")
    canvas.save(p, quality=84, optimize=True)
    print("写入", p, canvas.size, "共 %d 张" % len(files))

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cap", type=int, default=512)
    ap.add_argument("--only", choices=["a", "b"])
    ap.add_argument("--sheet", action="store_true", help="生成对比总览图")
    ap.add_argument("--inputs", action="store_true", help="生成输入样本缩略总览")
    ap.add_argument("--picks", action="store_true", help="只为对比图重跑选中的几页")
    args = ap.parse_args()

    if args.inputs:
        sheet_inputs()
        return
    if args.only in (None, "a"):
        track_a(args.cap, sheet=args.sheet)
        sweep_a(args.cap)
    if args.picks:
        import onnxruntime as ort
        ort.set_default_logger_severity(3)
        sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
        cache = load_picks(sess, args.cap)
        sheet_b_zoom(cache, 4)
        return
    if args.only in (None, "b"):
        import onnxruntime as ort
        ort.set_default_logger_severity(3)
        sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
        cache, _ = track_b(sess, args.cap)
        if args.sheet:
            sheet_b(cache, ["bw_action", "bw_shoujo", "bw_night", "bw_mecha",
                            "bw_scenery", "bw_city", "bw_body", "hr_08",
                            "lowres_08", "col_school", "col_water", "pastel_room"])


if __name__ == "__main__":
    main()
