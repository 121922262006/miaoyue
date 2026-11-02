# -*- coding: utf-8 -*-
"""学生网效果可视化：原页 | 基线(现有管线) | 学生 | 教师(CD)。

同时打印每页的客观指标。看这张图能立刻判断学生是「真学会了纠色」
还是「把整页染成一个色调去骗指标」。
"""
import os, sys, glob, argparse
import numpy as np
import torch
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)
from distill_net import ColorFixer
from distill_train import FullPage


def to_rgb(gray, cbcr):
    """keep-luma 合成：亮度取原页，色度取给定值。"""
    y = gray * 255.0
    cb, cr = cbcr[0] * 255.0, cbcr[1] * 255.0
    r = y + 1.402 * cr
    g = y - 0.344136 * cb - 0.714136 * cr
    b = y + 1.772 * cb
    return np.clip(np.stack([r, g, b], -1), 0, 255).astype(np.uint8)


def metrics_of(cbcr, tgt, gray):
    ct = np.hypot(tgt[0], tgt[1])
    cp = np.hypot(cbcr[0], cbcr[1])
    m = (ct > 0.08) & (gray > 0.10)
    if m.sum() < 2000:
        return None
    ap = np.arctan2(cbcr[1][m], cbcr[0][m])
    at = np.arctan2(tgt[1][m], tgt[0][m])
    dh = np.degrees(np.abs(np.angle(np.exp(1j * (ap - at)))))
    paper = (gray > 0.90) & (ct < 0.02)
    return dict(w60=float((dh <= 60).mean() * 100), med=float(np.median(dh)),
                sat=float(cp[m].mean() / max(ct[m].mean(), 1e-9)),
                bleed=float(cp[paper].mean()) if paper.sum() > 100 else 0.0)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--ckpt', default=r'C:/Users/17003/AppData/Local/Temp/cr/ckpt/best.pt')
    ap.add_argument('--ds', default=r'C:/Users/17003/AppData/Local/Temp/cr/ds')
    ap.add_argument('--pages', default='13,14,15,16')
    ap.add_argument('--out', default=r'C:/Users/17003/AppData/Local/Temp/cr/distill/vis')
    ap.add_argument('--scale', type=float, default=0.5)
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)

    ck = torch.load(args.ckpt, map_location='cpu', weights_only=False)
    model = ColorFixer(ck.get('base', 32))
    model.load_state_dict(ck['model'])
    model.eval()
    print('载入 %s（ep%s）' % (args.ckpt, ck.get('ep', '?')))

    for p in [int(x) for x in args.pages.split(',')]:
        f = os.path.join(args.ds, 'p%03d.npz' % p)
        if not os.path.exists(f):
            print('  缺 %s' % f); continue
        pg = FullPage(f)
        with torch.no_grad():
            pred = model(torch.from_numpy(pg.gray)[None, None],
                         torch.from_numpy(pg.old)[None],
                         torch.from_numpy(pg.ref)[None]).numpy()[0]

        m_o = metrics_of(pg.old, pg.tgt, pg.gray)
        m_p = metrics_of(pred, pg.tgt, pg.gray)
        if m_o and m_p:
            print('  p%-3d 基线 60°内 %5.1f%% 彩度×%.2f 渗色 %.4f  →  学生 %5.1f%% 彩度×%.2f 渗色 %.4f'
                  % (p, m_o['w60'], m_o['sat'], m_o['bleed'], m_p['w60'], m_p['sat'], m_p['bleed']))

        ims = [to_rgb(pg.gray, pg.old), to_rgb(pg.gray, pred), to_rgb(pg.gray, pg.tgt)]
        s = args.scale
        H, W = pg.gray.shape
        tiles = [Image.fromarray(np.asarray(Image.fromarray(pg.gray * 255).convert('L').convert('RGB')))]
        tiles += [Image.fromarray(x) for x in ims]
        tw, th = int(W * s), int(H * s)
        tiles = [t.resize((tw, th), Image.LANCZOS) for t in tiles]
        g = Image.new('RGB', (tw * 4 + 24, th), (24, 24, 24))
        for i, t in enumerate(tiles):
            g.paste(t, (i * (tw + 8), 0))
        dst = os.path.join(args.out, 'p%03d_cmp.png' % p)
        g.save(dst)
        print('     → %s' % dst)


if __name__ == '__main__':
    main()
