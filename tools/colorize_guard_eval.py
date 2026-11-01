# -*- coding: utf-8 -*-
"""暗部抑制参数扫描：lo/hi 与整体增益 gain 的取舍（一次性评估脚本）。

只在"保亮度 + 暗部抑制"这一族里比较，输出 2x2 图与统计。
"""
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import colorize_compose_eval as C  # noqa: E402

SAMPLES = os.path.join(HERE, "real_samples")
OUT_DIR = os.path.join(HERE, "colorize_out")
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")


def load_small(name, cap):
    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
    for ext in ("jpg", "webp", "jpeg", "png"):
        p = os.path.join(SAMPLES, "%s.%s" % (name, ext))
        if os.path.exists(p):
            break
    im = Image.open(p).convert("RGB")
    gray = im.convert("L")
    inp, (tw, th) = C.prep(gray, cap)
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    small = Image.fromarray(
        (np.clip(out[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")
    return im, gray, small, (tw, th)


def main():
    name = sys.argv[1] if len(sys.argv) > 1 else "hr_03"
    cap = int(sys.argv[2]) if len(sys.argv) > 2 else 512
    im, gray, small, sz = load_small(name, cap)
    y = np.asarray(gray, dtype=np.float32)
    dark = y < 70
    bright = y > 235

    combos = [
        ("lo.06 hi.35", dict(lo=0.06, hi=0.35, gain=1.0)),
        ("lo.06 hi.35 g1.20", dict(lo=0.06, hi=0.35, gain=1.20)),
        ("lo.10 hi.45", dict(lo=0.10, hi=0.45, gain=1.0)),
        ("lo.06 hi.25 g1.10", dict(lo=0.06, hi=0.25, gain=1.10)),
    ]
    x0, y0, _, _ = C.pick_crop(gray, 150, 110)
    box = (x0, y0, x0 + 150, y0 + 110)
    tw2, th2 = int(150 * 3.2), int(110 * 3.2)
    canvas = Image.new("RGB", (tw2 * 2 + 12, (th2 + 22) * 2 + 12), "white")
    d = ImageDraw.Draw(canvas)
    for i, (lab, kw) in enumerate(combos):
        rgb = C.compose_c_keep_luma_dark_guard(gray, small, **kw)
        _, cb, cr = C.ycc(rgb)
        ch = np.hypot(cb, cr)
        print("%-22s 彩度 %5.1f | 黑线 %5.1f | 纸 %5.1f"
              % (lab, ch.mean(), ch[dark].mean(), ch[bright].mean()))
        r, c = divmod(i, 2)
        t = Image.fromarray(rgb.astype(np.uint8)).crop(box).resize((tw2, th2), Image.NEAREST)
        px, py = c * (tw2 + 12), r * (th2 + 22)
        d.text((px + 4, py + 5), lab, fill=(0, 0, 0))
        canvas.paste(t, (px, py + 20))
    outp = os.path.join(OUT_DIR, "guard_%s_cap%d.png" % (name, cap))
    canvas.save(outp)
    print(outp)


if __name__ == "__main__":
    main()
