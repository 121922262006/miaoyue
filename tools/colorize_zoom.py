# -*- coding: utf-8 -*-
"""把 cmp_* 的同一块区域做成 2x2 大图（避免一张图太宽被缩得看不清）。

用法: python tools/colorize_zoom.py hr_05 160 120 4
"""
import os
import sys

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
SAMPLES = os.path.join(HERE, "real_samples")
OUT_DIR = os.path.join(HERE, "colorize_out")
MODEL = os.path.join(HERE, "colorize_models", "manga-colorize-fp16.onnx")


def _round32(v):
    return max(32, int(round(v / 32.0)) * 32)


def main():
    name = sys.argv[1] if len(sys.argv) > 1 else "hr_05"
    cw = int(sys.argv[2]) if len(sys.argv) > 2 else 160
    ch = int(sys.argv[3]) if len(sys.argv) > 3 else 120
    zoom = float(sys.argv[4]) if len(sys.argv) > 4 else 4.0
    cap = int(sys.argv[5]) if len(sys.argv) > 5 else 512
    box_arg = sys.argv[6] if len(sys.argv) > 6 else ""

    sys.path.insert(0, HERE)
    import colorize_compose_eval as C

    f = None
    for ext in ("jpg", "webp", "jpeg", "png"):
        p = os.path.join(SAMPLES, "%s.%s" % (name, ext))
        if os.path.exists(p):
            f = p
            break
    im = Image.open(f).convert("RGB")
    gray = im.convert("L")

    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    sess = ort.InferenceSession(MODEL, providers=["CPUExecutionProvider"])
    inp, (tw, th) = C.prep(gray, cap)
    out = sess.run(None, {sess.get_inputs()[0].name: inp})[0]
    small = Image.fromarray(
        (np.clip(out[0].transpose(1, 2, 0), 0, 1) * 255 + 0.5).astype(np.uint8), "RGB")

    va = C.compose_a_rgb_scale(gray, small)
    vb = C.compose_b_keep_luma(gray, small)
    vc = C.compose_c_keep_luma_dark_guard(gray, small)

    if box_arg:
        x0, y0 = [int(v) for v in box_arg.split(",")]
    else:
        x0, y0, _, _ = C.pick_crop(gray, cw, ch)
    box = (x0, y0, x0 + cw, y0 + ch)

    tiles = [
        (im, "original (BW)"),
        (Image.fromarray(va.astype(np.uint8)), "A: RGB scale (old)"),
        (Image.fromarray(vb.astype(np.uint8)), "B: keep luma"),
        (Image.fromarray(vc.astype(np.uint8)), "C: keep luma + dark guard"),
    ]
    tw2, th2 = int(cw * zoom), int(ch * zoom)
    canvas = Image.new("RGB", (tw2 * 2 + 12, (th2 + 22) * 2 + 12), "white")
    d = ImageDraw.Draw(canvas)
    for i, (img, lab) in enumerate(tiles):
        r, c = divmod(i, 2)
        t = img.convert("RGB").crop(box).resize((tw2, th2), Image.NEAREST)
        px, py = c * (tw2 + 12), r * (th2 + 22)
        d.text((px + 4, py + 5), lab, fill=(0, 0, 0))
        canvas.paste(t, (px, py + 20))
    outp = os.path.join(OUT_DIR, "zoom_%s_%d_%d.png" % (name, x0, y0))
    canvas.save(outp)
    print(outp, canvas.size)


if __name__ == "__main__":
    main()
