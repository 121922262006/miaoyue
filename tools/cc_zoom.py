#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""放大看连通域纸白的单页效果：原图 / 现状 / 连通域，全尺寸并排。

用法：
    python tools/cc_zoom.py --cache tools/pc_digital16.npz --dir tools/test_book \
        --idx 0,3,11 --out tools/bench_out/zoom_cc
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
import paper_cc as PC  # noqa: E402
import paper_eval as P  # noqa: E402


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--cache", required=True)
    ap.add_argument("--dir", required=True)
    ap.add_argument("--idx", default="0")
    ap.add_argument("--best", type=int, default=1)
    ap.add_argument("--out", required=True)
    ap.add_argument("--crop", default="", help="裁切区域 l,t,r,b（比例 0~1），如 0,0,1,0.5")
    args = ap.parse_args()

    files = sorted(glob.glob(os.path.join(args.dir, "*")))
    files = [f for f in files if f.lower().endswith((".png", ".jpg", ".jpeg", ".webp"))]
    z = np.load(args.cache, allow_pickle=True)
    name = [v[0] for v in PC.VARIANTS][args.best]

    idxs = [int(s) for s in args.idx.split(",") if s.strip()]
    for i in idxs:
        d = dict(name=os.path.basename(files[i]), size=tuple(z["sz%d" % i]),
                 y=z["y%d" % i], cbl=z["cb%d" % i], crl=z["cr%d" % i],
                 gl=z["gl%d" % i], gray=z["g%d" % i])
        p = PC.prepare(d, 246 / 255.0)
        v = PC.VARIANTS[args.best]
        rb, _ = PC.compose(p, "base", gray=d["gray"])
        rc, _ = PC.compose(p, v[1], v[2], v[3], gray=d["gray"], auto=v[4])
        src = Image.open(files[i]).convert("RGB")
        tiles = [src, Image.fromarray(rb, "RGB"), Image.fromarray(rc, "RGB")]
        if args.crop:
            l, t, r, b = [float(x) for x in args.crop.split(",")]
            w, h = src.size
            box = (int(l * w), int(t * h), int(r * w), int(b * h))
            tiles = [x.crop(box) for x in tiles]
        w, h = tiles[0].size
        sheet = Image.new("RGB", (w * 3 + 16, h), "white")
        for j, x in enumerate(tiles):
            sheet.paste(x, (j * (w + 8), 0))
        out = "%s_%02d.png" % (args.out, i + 1)
        sheet.save(out)
        print("%s  %dx%d  原图/现状/%s" % (out, sheet.width, sheet.height, name))


if __name__ == "__main__":
    main()
