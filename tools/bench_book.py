#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""整本 / 大批量上色基准：一本一本地跑完整管线，量三件事。

## 为什么要单独一个脚本

现有 `colorize_*_eval.py` 都是**逐页**评估（一张图算一次指标），
回答不了"整本看下来是什么体验"。而整本才会暴露两个真问题：

1. **逐页独立推理 → 同一个角色的发色逐页跳**。这是"整本上色"和
   "单页上色"的本质差别，单页评估永远看不到。
2. **批量跑得动吗**：内存会不会随页数涨、失败能不能续、结果占多少盘。

所以本脚本按"一本书 = 一个目录"跑完整管线（闸 → 推理 → 后处理 → 落盘），
逐页记录耗时与判定，最后算**全书色相一致性**。

## 一致性指标（都能一句话解释）

- `hue12`：饱和像素（彩度 > 0.15）的 12 桶色相直方图，按彩度加权。
- `相邻相似度`：`cos(hue12[i], hue12[i+1])`。**同一个人头发从粉变蓝，这里会掉到 0.6 以下。**
- `全书相似度`：所有页对的平均余弦（页数多时随机抽 200 对，避免 O(n²)）。
- `主色簇数`：把每页 top-1 色按 ΔHue < 15° 归并，看全书分成几簇。
  一个角色固定发色的正常漫画，这个数应该在个位数。

## 用法

    python tools/bench_book.py tools/real_samples
    python tools/bench_book.py <某本书的目录> --out tools/bench_out --json tools/bench_out.json
    python tools/bench_book.py 某本.cbz --limit 30

⚠ 只吃**目录 / 未加密的 zip**。加密 zip 会直接报错退出（AES 无解，别浪费时间）。
"""
import argparse
import io
import json
import os
import re
import sys
import time
import zipfile

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402
import colorize_quality_eval as Q  # noqa: E402
import line_dechroma_stress as S  # noqa: E402

IMG_EXT = (".jpg", ".jpeg", ".png", ".webp", ".bmp")
TH = (20.0, 60.0)          # 线条去色阈值，与 App 现用值一致


def gate_chroma(im):
    """App 的 `ColorizeBackend.chromaOf` 口径：**白点归一**后的平均彩度。

    为什么要归一：不归一的话，扫描偏黄的纸会让黑白页算出 8~10 的假彩度，
    整库的黑白本全被当成彩页跳过（0.13.47 就是这么坏的）。
    白点取最亮 0.3% 像素的均值，阈值 GATE_MONO=3 / GATE_COLOR=8。
    """
    a = np.asarray(im.convert("RGB"), np.float32)
    lum = a @ np.array([0.299, 0.587, 0.114], np.float32)
    thr = np.percentile(lum, 99.7)
    white = np.maximum(a[lum >= thr].mean(axis=0), 1.0)
    a = np.clip(a * (255.0 / white), 0, 255)
    r, g, b = a[..., 0], a[..., 1], a[..., 2]
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return float(np.hypot(cb, cr).mean())


def natural_key(s):
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r"(\d+)", s)]


# ─────────────────────── 页来源 ───────────────────────

class DirSource:
    def __init__(self, root):
        self.root = root
        self.names = [n for n in sorted(os.listdir(root), key=natural_key)
                      if n.lower().endswith(IMG_EXT)]

    def __len__(self):
        return len(self.names)

    def read(self, i):
        with open(os.path.join(self.root, self.names[i]), "rb") as f:
            return f.read()

    def label(self, i):
        return self.names[i]


class ZipSource:
    def __init__(self, path):
        self.z = zipfile.ZipFile(path)
        self.names = [n for n in sorted(self.z.namelist(), key=natural_key)
                      if n.lower().endswith(IMG_EXT) and not n.endswith("/")]

    def __len__(self):
        return len(self.names)

    def read(self, i):
        try:
            return self.z.read(self.names[i])
        except RuntimeError as e:
            raise SystemExit("读不出来：%s\n（AES 加密的包没密码就是无解，别试了）" % e)

    def label(self, i):
        return os.path.basename(self.names[i])


def open_source(p):
    if os.path.isdir(p):
        return DirSource(p)
    if zipfile.is_zipfile(p):
        return ZipSource(p)
    raise SystemExit("既不是目录也不是 zip：%s" % p)


# ─────────────────────── 一致性 ───────────────────────

def hue_hist(rgb, box=None):
    """饱和像素的 12 桶色相直方图（按彩度加权），已归一化。

    `box` = (l, t, r, b) 像素框；传中心框是为了**排除背景**。
    为什么需要：整本里每页场景不同（教室/公园/雨中），背景色本来就该不一样，
    直接比全页会把"背景本来就不同"算成"颜色在跳"。人物通常在画面中心，
    用中心框能把背景的干扰压下去 —— 但它是近似，最终仍要看图。
    """
    a = np.asarray(rgb, np.float32) / 255.0
    if box is not None:
        a = a[box[1]:box[3], box[0]:box[2]]
    mx = a.max(axis=2)
    mn = a.min(axis=2)
    sat = np.where(mx > 1e-6, (mx - mn) / np.maximum(mx, 1e-6), 0.0)
    w = np.clip(mx - mn, 0, 1)          # 彩度（0..1），当权重
    m = (sat > 0.15) & (w > 0.05)
    if m.sum() < 50:
        return np.zeros(12, np.float32), 0.0
    r, g, b = a[..., 0][m], a[..., 1][m], a[..., 2][m]
    mxv = np.maximum(np.maximum(r, g), b)
    mnv = np.minimum(np.minimum(r, g), b)
    d = mxv - mnv
    h = np.zeros_like(mxv)
    nz = d > 1e-6
    ir = nz & (mxv == r)
    ig = nz & (mxv == g) & ~ir
    ib = nz & ~ir & ~ig
    h[ir] = ((g[ir] - b[ir]) / d[ir]) % 6
    h[ig] = (b[ig] - r[ig]) / d[ig] + 2
    h[ib] = (r[ib] - g[ib]) / d[ib] + 4
    h = h * 60.0
    ww = w[m]
    hist = np.zeros(12, np.float32)
    idx = (h // 30).astype(int) % 12
    np.add.at(hist, idx, ww)
    s = hist.sum()
    return (hist / s if s > 0 else hist), float(m.sum()) / m.size


def center_box(im):
    """人物通常所在的中心框：宽 56%、高 72%，居中偏上（头在偏上）。"""
    w, h = im.size
    bw, bh = int(w * 0.56), int(h * 0.72)
    l = (w - bw) // 2
    t = int(h * 0.06)
    return (l, t, l + bw, t + bh)


def top_hue(rgb, box=None):
    hist, cov = hue_hist(rgb, box)
    if hist.sum() <= 0:
        return None
    return int(np.argmax(hist)) * 30 + 15


def second(hist):
    t = top3(np.asarray(hist, np.float32))
    return t[1] if len(t) >= 2 else None


def cos(a, b):
    na, nb = np.linalg.norm(a), np.linalg.norm(b)
    if na < 1e-9 or nb < 1e-9:
        return float("nan")
    return float(np.dot(a, b) / (na * nb))


def inter(a, b):
    """直方图交集：sum(min)。比余弦敏感 —— 余弦在一个桶占 95% 时会恒等于 1.000。"""
    return float(np.minimum(a, b).sum())


def top3(hist):
    idx = np.argsort(hist)[::-1][:3]
    return [int(i) * 30 + 15 for i in idx if hist[i] > 0.03]


# ─────────────────────── 主流程 ───────────────────────

def run(src, sess, cap, out_dir, limit=None, quiet=False):
    n = len(src) if limit is None else min(limit, len(src))
    if n == 0:
        raise SystemExit("没有页")
    os.makedirs(out_dir, exist_ok=True)
    rows = []
    t_all = time.time()

    for i in range(n):
        t0 = time.time()
        raw = src.read(i)
        im = Image.open(io.BytesIO(raw)).convert("RGB")
        t_read = time.time() - t0

        t0 = time.time()
        bw = Q.desaturate(im)
        c = gate_chroma(im)                       # 闸：与 App 同口径
        gate = "MONO" if c < 3.0 else ("UNSURE" if c < 8.0 else "COLORED")
        t_gate = time.time() - t0

        rec = dict(page=src.label(i), size=list(im.size), chroma=round(c, 2),
                   gate=gate, t_read=round(t_read, 3), t_gate=round(t_gate, 3))
        cb_ = center_box(im)
        if gate == "COLORED":
            # 彩页跳过（App 的批量路径就是这么做的）；一致性统计仍用原图
            hist, cov = hue_hist(im)
            hist_c, _ = hue_hist(im, cb_)
            rec.update(skipped=True, hue=top_hue(im), hue_c=top_hue(im, cb_),
                       hue2=second(hist), hue2_c=second(hist_c), cov=round(cov, 4))
            rec["hist"] = hist.tolist()
            rec["hist_c"] = hist_c.tolist()
            rows.append(rec)
            if not quiet:
                print("%3d/%d %-22s %5dx%-5d C=%5.2f 跳过(彩页) %5.1fs" % (
                    i + 1, n, rec["page"][:22], im.size[0], im.size[1], c,
                    time.time() - t0), flush=True)
            continue

        t0 = time.time()
        inp, (tw, th) = C.prep(bw.convert("L"), cap)
        o = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
        small = Image.fromarray(
            (np.clip(o[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
        t_infer = time.time() - t0

        t0 = time.time()
        y_full, _, _ = Q.ycc_planes(bw, small, im.size)
        gl = np.asarray(bw.convert("L").resize((tw, th), Image.BILINEAR), np.float32) / 255.0
        _, cbl, crl = C.ycc(np.asarray(small, np.float32))
        rgb = S.post_at(y_full, cbl / 255.0, crl / 255.0, gl, bw, TH)
        out = Image.fromarray(rgb, "RGB")
        t_post = time.time() - t0

        t0 = time.time()
        op = os.path.join(out_dir, os.path.splitext(rec["page"])[0] + ".jpg")
        out.save(op, quality=88, subsampling=1)
        t_write = time.time() - t0

        hist, cov = hue_hist(out)
        hist_c, _ = hue_hist(out, cb_)
        rec.update(skipped=False, hue=top_hue(out), hue_c=top_hue(out, cb_),
                   hue2=second(hist), hue2_c=second(hist_c), cov=round(cov, 4),
                   t_infer=round(t_infer, 3), t_post=round(t_post, 3),
                   t_write=round(t_write, 3), out_kb=os.path.getsize(op) // 1024)
        rec["hist"] = hist.tolist()
        rec["hist_c"] = hist_c.tolist()
        rows.append(rec)
        if not quiet:
            print("%3d/%d %-22s %5dx%-5d C=%5.2f %-6s 推理%5.1fs 后处理%4.2fs 出%4dKB" % (
                i + 1, n, rec["page"][:22], im.size[0], im.size[1], c, gate,
                t_infer, t_post, rec["out_kb"]), flush=True)

    return summarize(rows, time.time() - t_all, out_dir)


def report_hues(tag, hues):
    """把一串"每页主色"做集中度分析。`hues` 里允许 None（该页没有饱和像素）。"""
    hues = [h for h in hues if h is not None]
    if not hues:
        print("  %s：没有页带色度" % tag)
        return None
    b = np.bincount([h // 30 % 12 for h in hues], minlength=12)
    top = int(np.argmax(b))
    share = float(b[top] + b[(top + 1) % 12] + b[(top - 1) % 12]) / len(hues)
    dev = [abs(((h - top * 30 - 15 + 180) % 360) - 180) for h in hues]
    off = [i for i, d in enumerate(dev) if d > 30]
    print("  %s：%d 个色相桶；最大簇 %.0f%%；偏离中位 %.0f° 最大 %.0f°；"
          "跳色 %d/%d（%.0f%%）%s" % (
              tag, int((b > 0).sum()), 100 * share,
              float(np.median(dev)), float(np.max(dev)),
              len(off), len(hues), 100.0 * len(off) / len(hues),
              ("→ 第 " + ",".join(str(i + 1) for i in off[:10]) + " 页") if off else ""))
    return dict(buckets=int((b > 0).sum()), share=share,
                dev_median=float(np.median(dev)), dev_max=float(np.max(dev)),
                off=len(off), n=len(hues))


def summarize(rows, elapsed, out_dir):
    done = [r for r in rows if not r["skipped"]]
    print()
    print("=" * 96)
    print("整本结果：%d 页（上色 %d / 跳过彩页 %d），总耗时 %.1f s" % (
        len(rows), len(done), len(rows) - len(done), elapsed))
    if done:
        ti = sorted(r["t_infer"] for r in done)
        tp = sorted(r["t_post"] for r in done)
        print("推理/页：中位 %.2f s，P90 %.2f s，最快 %.2f，最慢 %.2f" % (
            ti[len(ti) // 2], ti[int(len(ti) * 0.9)], ti[0], ti[-1]))
        print("后处理/页：中位 %.2f s（导向滤波 + 纸白 + 线条去色）" % tp[len(tp) // 2])
        kb = sum(r["out_kb"] for r in done) / len(done)
        print("输出：平均 %d KB/页，整本 %.1f MB" % (kb, kb * len(done) / 1024))
        print("整本净耗时 %.1f s（%.1f s/页）" % (elapsed, elapsed / len(rows)))

    # 一致性：只在上色的页之间比（彩页本来就该有自己的颜色）
    print()
    print("-" * 96)
    print("全书色相一致性（只算上色页）")
    for tag, hk, uk, u2 in (("全页（含背景）", "hist", "hue", "hue2"),
                            ("中心框（人物所在，排除背景）", "hist_c", "hue_c", "hue2_c")):
        hs = [np.asarray(r[hk], np.float32) for r in done if hk in r]
        print()
        print("【%s】" % tag)
        if len(hs) >= 2:
            adj = [inter(hs[i], hs[i + 1]) for i in range(len(hs) - 1)]
            rnd = np.random.RandomState(0)
            pairs = [(rnd.randint(len(hs)), rnd.randint(len(hs)))
                     for _ in range(min(200, len(hs) * 3))]
            far = [inter(hs[a], hs[b]) for a, b in pairs if a != b]
            print("  相邻页直方图交集：中位 %.3f，最低 %.3f  ← <0.6 说明颜色在页间跳" % (
                float(np.median(adj)) if adj else float("nan"),
                float(np.min(adj)) if adj else float("nan")))
            print("  任意两页交集：中位 %.3f  ← 明显低于相邻值 = 全书有多个配色中心" % (
                float(np.median(far)) if far else float("nan")))
        # 主色几乎总是肤色（15° 一带），所以"第二主色"才是发色/衣服色，
        # 跳色主要看这一行 —— 只看主色会得到"永远一致"的假结论。
        report_hues("主色", [r.get(uk) for r in done])
        report_hues("第二主色", [r.get(u2) for r in done])
    print()
    print("逐页前三色（全页）：%s" % " | ".join(
        "/".join(str(x) for x in top3(np.asarray(r["hist"], np.float32)))
        for r in done[:20]))
    print("-" * 96)
    return dict(rows=rows, elapsed=elapsed, out_dir=out_dir)


def make_sheet(src, rows, out_dir, path, cols=4, cell=190, limit=12):
    """原图 / 上色 并排的总览图。整本一致性只能靠眼睛最终确认，指标只是筛子。"""
    from PIL import ImageDraw
    done = [r for r in rows if not r["skipped"]][:limit]
    if not done:
        return None
    rowsn = (len(done) + cols - 1) // cols
    pad = 6
    W = cols * (2 * cell + pad) + pad
    Hh = rowsn * (int(cell * 1216 / 832) + 22) + pad
    sheet = Image.new("RGB", (W, Hh), "white")
    dr = ImageDraw.Draw(sheet)
    ch = int(cell * 1216 / 832)
    for i, r in enumerate(done):
        cx = pad + (i % cols) * (2 * cell + pad)
        cy = pad + (i // cols) * (ch + 22)
        idx = [j for j, x in enumerate(rows) if x["page"] == r["page"]][0]
        a = Image.open(io.BytesIO(src.read(idx))).convert("RGB")
        a.thumbnail((cell, ch))
        sheet.paste(a, (cx, cy + 14))
        op = os.path.join(out_dir, os.path.splitext(r["page"])[0] + ".jpg")
        b = Image.open(op).convert("RGB")
        b.thumbnail((cell, ch))
        sheet.paste(b, (cx + cell, cy + 14))
        dr.text((cx + 2, cy + 2), "%s  C=%.1f %s" % (
            r["page"][:16], r["chroma"], r["gate"]), fill=(0, 0, 0))
    sheet.save(path, quality=90)
    print("对比总览：%s（%d 组，左原图 / 右上色）" % (path, len(done)))
    return path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src")
    ap.add_argument("--out", default=os.path.join(HERE, "bench_out"))
    ap.add_argument("--json", default=None)
    ap.add_argument("--sheet", default=None, help="另存一张 原图/上色 总览图")
    ap.add_argument("--limit", type=int, default=None)
    ap.add_argument("--cap", type=int, default=512, help="推理长边（与 App 的 CAP 对齐）")
    ap.add_argument("--quiet", action="store_true")
    args = ap.parse_args()

    import onnxruntime as ort
    sess = ort.InferenceSession(C.MODEL, providers=["CPUExecutionProvider"])
    src = open_source(args.src)
    print("来源：%s  (%d 页)  模型：%s" % (args.src, len(src), os.path.basename(C.MODEL)))
    res = run(src, sess, args.cap, args.out, args.limit, args.quiet)

    if args.sheet:
        make_sheet(src, res["rows"], args.out, args.sheet)
    if args.json:
        json.dump(res, open(args.json, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print("已写 %s" % args.json)


if __name__ == "__main__":
    main()
