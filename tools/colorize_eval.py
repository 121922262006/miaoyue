# -*- coding: utf-8 -*-
"""AI 上色 · 第 1 步「效果验证」（对应 docs/design/AI上色评估.md §4 步 1）。

目标不是指标，是**肉眼判断"能不能看"** —— 评估文档把这一步定为唯一能提前判死刑的一步。
本工具把真实黑白页跑一遍无参考上色，输出并排图与一张总览图，供人直接看。

模型：`manga-colorization-v2` 的 fp16 ONNX 生成器
（`Nyora-Manga/manga-colorization-v2-onnx`，MIT；上游 `qweasdd/manga-colorization-v2`）。
  输入 [1,5,H,W]：ch0 = 灰度 0..1；ch1-3 = 色彩提示 ((c-0.5)/0.5)，无提示填 0；
                ch4 = 提示掩码，无提示填 0。H,W 需为 32 的倍数。
  输出 [1,3,H,W]：RGB 0..1。
> 关键：这个模型**带色彩提示通道** —— 这正好是评估文档「坎 1 配色一致性」的轻量解法
> （给一次发色/服色，整章跟随），所以第 1 步顺带把它测了。

用法:
  python tools/colorize_eval.py                     # 跑 tools/real_samples 全部
  python tools/colorize_eval.py --cap 1024          # 限制推理长边
  python tools/colorize_eval.py --hint-test         # 额外做一次"发色提示"对照
"""
import argparse
import glob
import json
import os
import time

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")
SAMPLES = os.path.join(HERE, "real_samples")
OUT_DIR = os.path.join(HERE, "colorize_out")
INDEX = os.path.join(HERE, "real_samples.json")


def _round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def prep(gray_img, cap):
    """灰度 PIL -> (输入 [1,5,H,W] float32, 推理尺寸)。长边受 cap 限制，H/W 取 32 倍数。"""
    w, h = gray_img.size
    s = min(1.0, cap / float(max(w, h)))
    tw, th = _round32(w * s), _round32(h * s)
    g = np.asarray(gray_img.resize((tw, th), Image.LANCZOS), dtype=np.float32) / 255.0
    inp = np.zeros((1, 5, th, tw), dtype=np.float32)
    inp[0, 0] = g                      # ch0 灰度
    # ch1-3 色彩提示 / ch4 掩码 全 0 = 无提示
    return inp, (tw, th)


def colorize(sess, gray_img, cap=1280, hint=None):
    """gray_img: PIL 'L'。hint: (rgb01, mask L) 可选。返回 (RGB PIL 原尺寸, 秒)。"""
    inp, (tw, th) = prep(gray_img, cap)
    if hint is not None:
        rgb01, mask = hint
        rgb01 = np.asarray(Image.fromarray((rgb01 * 255).astype(np.uint8)).resize((tw, th)), np.float32) / 255.0
        ch = (rgb01 - 0.5) / 0.5                       # 与模型卡一致：((c-0.5)/0.5)
        mk = np.asarray(mask.resize((tw, th), Image.NEAREST), np.float32) / 255.0
        ch = ch * mk[..., None]                        # 掩码外清零，否则提示色会全局串色
        inp[0, 1:4] = ch.transpose(2, 0, 1)
        inp[0, 4] = mk
    t0 = time.time()
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    dt = time.time() - t0
    rgb = np.clip(out[0].transpose(1, 2, 0), 0, 1)
    im = Image.fromarray((rgb * 255 + 0.5).astype(np.uint8), "RGB")
    return im.resize(gray_img.size, Image.LANCZOS), dt


def chroma(im):
    a = np.asarray(im.convert("RGB"), dtype=np.float32)
    return float(np.mean(a.max(axis=2) - a.min(axis=2)))


def side_by_side(bw, col, out_path, zoom=1.0):
    if zoom != 1.0:
        sz = (max(1, int(bw.width * zoom)), max(1, int(bw.height * zoom)))
        bw = bw.resize(sz, Image.LANCZOS)
        col = col.resize(sz, Image.LANCZOS)
    H = max(bw.height, col.height)
    W = bw.width + col.width + 12
    canvas = Image.new("RGB", (W, H + 22), "white")
    canvas.paste(bw.convert("RGB"), (0, 22))
    canvas.paste(col, (bw.width + 12, 22))
    d = ImageDraw.Draw(canvas)
    d.text((4, 6), "original (BW)", fill=(0, 0, 0))
    d.text((bw.width + 16, 6), "colorized", fill=(0, 0, 0))
    canvas.save(out_path)
    return out_path


def montage(items, out_path, thumb_w=260):
    """items: [(bw, col, label)] -> 两列多行的总览图。"""
    cells = []
    for bw, col, label in items:
        s = thumb_w / float(bw.width)
        cells.append((bw.resize((thumb_w, max(1, int(bw.height * s))), Image.LANCZOS),
                      col.resize((thumb_w, max(1, int(bw.height * s))), Image.LANCZOS), label))
    row_h = [max(a.height, b.height) + 20 for a, b, _ in cells]
    per_row = 4
    rows = (len(cells) + per_row - 1) // per_row
    col_w = thumb_w * 2 + 16
    W = per_row * col_w + 8
    H = sum(max(row_h[i * per_row:(i + 1) * per_row]) for i in range(rows)) + 8
    canvas = Image.new("RGB", (W, H), "white")
    d = ImageDraw.Draw(canvas)
    y = 4
    for r in range(rows):
        rh = max(row_h[r * per_row:(r + 1) * per_row])
        for c in range(per_row):
            i = r * per_row + c
            if i >= len(cells):
                break
            a, b, lab = cells[i]
            x = 4 + c * col_w
            canvas.paste(a, (x, y + 16))
            canvas.paste(b, (x + thumb_w + 8, y + 16))
            d.text((x, y + 2), lab[:40], fill=(0, 0, 0))
        y += rh
    canvas.save(out_path)
    return out_path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cap", type=int, default=1280, help="推理长边上限")
    ap.add_argument("--hint-test", action="store_true", help="额外跑一次发色提示对照")
    ap.add_argument("--only", default="", help="只跑文件名含该串的图")
    args = ap.parse_args()

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    if not os.path.exists(MODEL):
        print("缺模型：%s\n下载见 docs/design/AI上色效果验证-*.md" % MODEL)
        return
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])

    files = sorted(glob.glob(os.path.join(SAMPLES, "*")))
    if args.only:
        files = [f for f in files if args.only in os.path.basename(f)]
    os.makedirs(OUT_DIR, exist_ok=True)

    print("%-22s %10s %8s %9s %8s" % ("文件", "尺寸", "原图彩度", "耗时s", "上色彩度"))
    items = []
    rows = []
    for f in files:
        try:
            im = Image.open(f).convert("RGB")
        except Exception as e:
            print("  跳过 %s: %s" % (f, e))
            continue
        gray = im.convert("L")
        try:
            col, dt = colorize(sess, gray, cap=args.cap)
        except Exception as e:
            print("  失败 %s: %s" % (os.path.basename(f), e))
            continue
        name = os.path.splitext(os.path.basename(f))[0]
        c_in, c_out = chroma(im), chroma(col)
        print("%-22s %10s %8.1f %9.2f %8.1f"
              % (name, "%dx%d" % im.size, c_in, dt, c_out))
        outp = side_by_side(im, col, os.path.join(OUT_DIR, "%s_sbs.png" % name))
        col.save(os.path.join(OUT_DIR, "%s_color.png" % name))
        items.append((im, col, name))
        rows.append(dict(file=os.path.basename(f), size=list(im.size), in_chroma=c_in,
                         out_chroma=c_out, seconds=dt, sbs=os.path.relpath(outp, HERE)))

    if items:
        m = montage(items, os.path.join(OUT_DIR, "montage.png"))
        print("\n总览图: %s\n逐页并排: %s\\*_sbs.png" % (m, OUT_DIR))
    with open(os.path.join(OUT_DIR, "results.json"), "w", encoding="utf-8") as fp:
        json.dump(rows, fp, ensure_ascii=False, indent=2)

    if args.hint_test and files:
        f = files[0]
        im = Image.open(f).convert("RGB")
        gray = im.convert("L")
        # 做一个"发色提示"：取图像上半部中间区域，标记为粉色头发
        W, H = gray.size
        m = Image.new("L", (W, H), 0)
        d = ImageDraw.Draw(m)
        d.ellipse((int(W * 0.3), int(H * 0.1), int(W * 0.7), int(H * 0.3)), fill=255)
        hint_rgb = np.zeros((H, W, 3), np.float32)
        hint_rgb[..., 0] = 0.95; hint_rgb[..., 1] = 0.55; hint_rgb[..., 2] = 0.75
        col, dt = colorize(sess, gray, cap=args.cap, hint=(hint_rgb, m))
        side_by_side(im, col, os.path.join(OUT_DIR, "%s_hint.png" % os.path.splitext(os.path.basename(f))[0]))
        print("发色提示对照: %s\\*_hint.png（%.2fs）" % (OUT_DIR, dt))


if __name__ == "__main__":
    main()
