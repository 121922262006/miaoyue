# -*- coding: utf-8 -*-
"""从真实漫画语料里挑 C2 验证样本。

为什么要它：原来 enhance_ab.py 只有仓库里 1 张真实页 + 合成退化，"验证"的说服力不够。
用户本机 C:\\Users\\17003\\Downloads 下有 e-hentai 图包（真实漫画扫描/汉化页）：
  EH-A1-640jpg : 7653 个画廊 / 60.6 万页，全部 <=640px —— 天然"真实低清源"（上屏即 ~2x）
  EH-动图作品  : 59 个画廊 / 2.6 万页，含 1200~1920px —— 可当 HR 真值

挑选启发式（尽量像"漫画页"而不是彩图/照片）：
  1. 竖版（h > w）
  2. 低饱和（黑白线稿；彩页不要）
  3. 边缘密（线稿多，不是渐变大图）
  4. det 检出足够多的文本框（有对白，OCR 才有意义）

两阶段：先便宜的缩略图统计筛出候选，再跑 det 数文本框，取 top-n。
选中的页会**复制**到 tools/real_samples/（已 gitignore，真实且可能含成人内容，不入库）。

用法:
  python tools/pick_real_samples.py --set hr     --n 8
  python tools/pick_real_samples.py --set lowres --n 12
  python tools/pick_real_samples.py --set both   --n 8
"""
import argparse
import json
import os
import random
import shutil
import sys

import numpy as np
from PIL import Image

Image.MAX_IMAGE_PIXELS = None

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "ocr_models"))

ROOTS = {
    "hr": r"C:\Users\17003\Downloads\EH-动图作品",
    "lowres": r"C:\Users\17003\Downloads\EH-A1-640jpg",
    "strip": r"C:\Users\17003\Downloads\EH-A1-640jpg",
}
EXTS = {".jpg", ".jpeg", ".png", ".webp"}
OUT_DIR = os.path.join(HERE, "real_samples")
INDEX = os.path.join(HERE, "real_samples.json")

# 候选规模：够挑，又不至于跑太久
SCAN = {
    "hr": dict(galleries=59, per_gallery=60),
    "lowres": dict(galleries=260, per_gallery=8),
    "strip": dict(galleries=300, per_gallery=8),
}


def list_files(root):
    """返回 {gallery_dir: [files]}，按目录名排序保证可复现。"""
    out = {}
    try:
        names = sorted(os.listdir(root))
    except OSError as e:
        print("  跳过 %s: %s" % (root, e), file=sys.stderr)
        return out
    for d in names:
        dp = os.path.join(root, d)
        if not os.path.isdir(dp):
            continue
        fs = [os.path.join(dp, f) for f in sorted(os.listdir(dp))
              if os.path.splitext(f)[1].lower() in EXTS]
        if fs:
            out[dp] = fs
    return out


def cheap_stats(path):
    """缩略图上的便宜统计：尺寸/饱和/边缘密度。"""
    with Image.open(path) as im:
        w, h = im.size
        rgb = im.convert("RGB")
    th = 200
    tw = max(1, int(round(th * w / max(1, h))))
    small = rgb.resize((tw, th), Image.BILINEAR)
    a = np.asarray(small, dtype=np.float32)
    sat = float(np.mean(a.max(axis=2) - a.min(axis=2)))
    g = np.asarray(small.convert("L"), dtype=np.float32)
    lap = np.abs(4 * g[1:-1, 1:-1] - g[:-2, 1:-1] - g[2:, 1:-1]
                 - g[1:-1, :-2] - g[1:-1, 2:])
    edge = float(lap.mean())
    return dict(w=w, h=h, sat=sat, edge=edge)


def text_stats(sess, path, max_side=1280):
    """跑 det，返回文本框数与文本面积占比。"""
    from ocr_ref2 import det_map, components, merge_boxes
    with Image.open(path) as im:
        img = np.asarray(im.convert("RGB"))
    prob, sx, sy = det_map(sess, img, max_side=max_side)
    raw = components((prob > 0.3).astype(np.uint8), prob)
    merged = merge_boxes(raw)
    boxes = [[int(b[0] * sx), int(b[1] * sy), int(b[2] * sx), int(b[3] * sy)] for b in merged]
    boxes = [b for b in boxes if (b[2] - b[0]) > 8 and (b[3] - b[1]) > 8]
    H, W = img.shape[:2]
    area = sum((b[2] - b[0]) * (b[3] - b[1]) for b in boxes) / float(W * H)
    return len(boxes), area


def collect(root, tag, rng):
    gal = list_files(root)
    keys = sorted(gal)
    rng.shuffle(keys)
    keys = keys[:SCAN[tag]["galleries"]]
    cand = []
    for k in keys:
        fs = gal[k]
        if len(fs) > SCAN[tag]["per_gallery"]:
            fs = rng.sample(fs, SCAN[tag]["per_gallery"])
        for p in fs:
            try:
                st = cheap_stats(p)
            except Exception:
                continue
            if st["h"] <= st["w"]:          # 要竖版
                continue
            if tag == "hr" and max(st["w"], st["h"]) < 1200:
                continue
            if tag == "lowres" and max(st["w"], st["h"]) > 660:
                continue
            if tag == "strip" and not (st["h"] >= 2.2 * st["w"] and max(st["w"], st["h"]) <= 1400):
                continue                    # 条漫：细长，且别太大
            if st["sat"] > 30:              # 要黑白线稿
                continue
            cand.append((p, st))
    return cand


def run_set(tag, n, rng, det):
    cand = collect(ROOTS[tag], tag, rng)
    print("[%s] 便宜筛选后候选: %d" % (tag, len(cand)))
    # 先用"边缘密度 / (1+饱和)"排序取前 200 跑 det（det 贵）
    cand.sort(key=lambda t: t[1]["edge"] / (1.0 + t[1]["sat"] / 10.0), reverse=True)
    short = cand[:200]
    scored = []
    for i, (p, st) in enumerate(short):
        try:
            nb, frac = text_stats(det, p, max_side=1280 if tag == "hr" else 960)
        except Exception as e:
            continue
        st.update(boxes=nb, textfrac=frac)
        if nb < 3:                          # 没对白，OCR 指标没意义
            continue
        # 综合分：文字面积占比为主，边缘密度为辅
        st["score"] = frac * 100.0 + st["edge"] / 20.0
        scored.append((p, st))
    scored.sort(key=lambda t: t[1]["score"], reverse=True)
    picked = scored[:n]
    out = []
    for i, (p, st) in enumerate(picked, 1):
        ext = os.path.splitext(p)[1].lower()
        dst = os.path.join(OUT_DIR, "%s_%02d%s" % (tag, i, ext))
        shutil.copy2(p, dst)
        rec = dict(set=tag, index=i, file=os.path.relpath(dst, HERE).replace("\\", "/"),
                   src=p, **st)
        out.append(rec)
        print("  %2d) %4dx%-5d sat%5.1f edge%6.2f 文本框%3d 占比%.3f  %s"
              % (i, st["w"], st["h"], st["sat"], st["edge"], st["boxes"], st["textfrac"],
                 os.path.basename(p)[:60]))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--set", dest="which", default="both", choices=["hr", "lowres", "strip", "both"])
    ap.add_argument("--n", type=int, default=8)
    ap.add_argument("--seed", type=int, default=20261018)
    args = ap.parse_args()

    rng = random.Random(args.seed)
    os.makedirs(OUT_DIR, exist_ok=True)

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    det = ort.InferenceSession(os.path.join(HERE, "ocr_models", "det.onnx"),
                              providers=["CPUExecutionProvider"])

    sets = ["hr", "lowres", "strip"] if args.which == "both" else [args.which]
    allrec = []
    if os.path.exists(INDEX):
        try:
            with open(INDEX, encoding="utf-8") as f:
                old = json.load(f)
            allrec = [r for r in old.get("samples", []) if r.get("set") not in sets]
        except Exception:
            allrec = []

    for tag in sets:
        allrec.extend(run_set(tag, args.n, rng, det))

    with open(INDEX, "w", encoding="utf-8") as f:
        json.dump({"roots": ROOTS, "seed": args.seed, "samples": allrec}, f,
                  ensure_ascii=False, indent=2)
    print("\n写出 %s（%d 条）" % (INDEX, len(allrec)))


if __name__ == "__main__":
    main()
