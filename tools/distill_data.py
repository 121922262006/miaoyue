# -*- coding: utf-8 -*-
"""构造蒸馏数据集：让学生网学会「看着参考页把错色改成对色」。

一条样本 = 一页：
  gray   原页灰度           uint8   H×W         ← 手机上永远有
  old    现有管线色度       f16     H×W×2       ← 61MB ONNX 的输出
  tgt    教师色度           f16     H×W×2       ← CD 逐格串联的最终颜色
  ref    参考页缩略         uint8   64×64×3     ← 参考册里挑一张

为什么目标直接取「最终成品图的色度」：
  学生要学会的是「最终看起来是什么颜色」，增益、keep-luma、抑制表都是中间量，
  不需要复现。直接匹配成品色度，避免了人为反推带来的误差。

为什么参考页要随机化（--shuffle-ref）：
  训练时固定一张参考，网络会忽略参考输入、直接背下整本书的颜色分布，
  上到新书就崩。随机换参考才能学到「参考如何影响输出」。
"""
import os, sys, glob, zipfile, io, argparse
import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

REF_THUMB = 64          # 参考页缩略边长


def ycc_chroma(rgb_u8):
    """→ (cb, cr)，量级约 ±0.5，与 eval 口径一致。"""
    a = rgb_u8.astype(np.float32) / 255.0
    r, g, b = a[..., 0], a[..., 1], a[..., 2]
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return cb, cr


def lum(rgb_u8):
    a = rgb_u8.astype(np.float32) / 255.0
    return 0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]


def ref_thumb(ref_rgb):
    """参考页 → 固定尺寸缩略 RGB（保留色度结构，丢掉细节）。"""
    im = Image.fromarray(ref_rgb).resize((REF_THUMB, REF_THUMB), Image.LANCZOS)
    return np.asarray(im, np.uint8)


def read_book_pages(book):
    z = zipfile.ZipFile(book)
    names = [n for n in sorted(z.namelist())
             if n.lower().endswith(('.jpg', '.jpeg', '.png', '.webp'))]
    return z, names


def build(book, cd_dir, refs, out_dir, page_range, shuffle_ref=True, seed=0,
          limit=None, use_onnx=False):
    os.makedirs(out_dir, exist_ok=True)
    rng = np.random.default_rng(seed)

    ref_thumbs = []
    for r in refs:
        if os.path.exists(r):
            ref_thumbs.append((os.path.basename(r), ref_thumb(np.asarray(Image.open(r).convert('RGB'), np.uint8))))
    if not ref_thumbs:
        raise SystemExit('没有可用的参考页')
    print('参考页候选: %s' % ', '.join(n for n, _ in ref_thumbs))

    sess = None
    if use_onnx:
        import onnxruntime as ort
        from guided_probe import MODEL
        from eval_colorize import prep_and_infer, compose_full
        sess = ort.InferenceSession(MODEL, providers=['CPUExecutionProvider'])
        print('现有管线 ONNX 就绪（逐页复算 old）')

    z, names = read_book_pages(book)
    stem = os.path.splitext(os.path.basename(book))[0]
    lo, hi = page_range
    made, skipped = 0, 0

    for pno in range(lo, hi + 1):
        if limit and made >= limit:
            break
        if pno < 1 or pno > len(names):
            continue
        tpath = os.path.join(cd_dir, '%s_p%03d.png' % (stem, pno))
        if not os.path.exists(tpath):
            skipped += 1
            continue

        page = np.asarray(Image.open(io.BytesIO(z.read(names[pno - 1]))).convert('RGB'), np.uint8)
        tgt_rgb = np.asarray(Image.open(tpath).convert('RGB'), np.uint8)
        if tgt_rgb.shape[:2] != page.shape[:2]:
            tgt_rgb = np.asarray(Image.fromarray(tgt_rgb).resize(
                (page.shape[1], page.shape[0]), Image.LANCZOS), np.uint8)

        gray = (lum(page) * 255.0 + 0.5).astype(np.uint8)

        if use_onnx:
            old_small, _ = prep_and_infer(sess, page)
            old_rgb = compose_full(page, old_small, None)
            ocb, ocr = ycc_chroma(old_rgb)
        else:
            # 没有 ONNX 时退化：old = 目标本身（仅用于跑通管线，训练无效）
            ocb, ocr = ycc_chroma(tgt_rgb)

        tcb, tcr = ycc_chroma(tgt_rgb)

        ri = rng.integers(len(ref_thumbs)) if shuffle_ref else 0
        ref = ref_thumbs[ri][1]

        dst = os.path.join(out_dir, 'p%03d.npz' % pno)
        np.savez_compressed(
            dst,
            gray=gray,
            old=np.stack([ocb, ocr], -1).astype(np.float16),
            tgt=np.stack([tcb, tcr], -1).astype(np.float16),
            ref=ref,
            ref_name=np.array(ref_thumbs[ri][0]),
        )
        made += 1
        # 统计一下这一页的差异，方便早发现异常
        m = (lum(tgt_rgb) > 0.15) & (np.hypot(tcb, tcr) > 0.05)
        if m.sum() > 500:
            dh = np.degrees(np.abs(np.angle(
                np.exp(1j * (np.arctan2(ocr[m], ocb[m]) - np.arctan2(tcr[m], tcb[m]))))))
            print('  p%-3d 差异像素%6d 色相中位%5.1f° → %s'
                  % (pno, int(m.sum()), float(np.median(dh)), os.path.basename(dst)), flush=True)
        else:
            print('  p%-3d 无有效彩色区 → %s' % (pno, os.path.basename(dst)), flush=True)

    print('\n完成 %d 页，跳过 %d 页（缺教师成品）→ %s' % (made, skipped, out_dir))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--book', default=os.path.join(HERE, 'real_book', 'book69.cbz'))
    ap.add_argument('--cd-dir', default=r'C:/Users/17003/AppData/Local/Temp/cr/full')
    ap.add_argument('--refs', nargs='*',
                    default=[os.path.join(HERE, 'real_book', 'pages', '%02d.webp' % p)
                             for p in (1, 67, 68, 69)],
                    help='参考页候选；训练时会随机挑一张')
    ap.add_argument('--out', default=r'C:/Users/17003/AppData/Local/Temp/cr/ds')
    ap.add_argument('--pages', default='2-66')
    ap.add_argument('--no-shuffle-ref', action='store_true', help='固定用第一张参考（会过拟合）')
    ap.add_argument('--no-onnx', action='store_true', help='不复算 old（调试用）')
    ap.add_argument('--limit', type=int)
    ap.add_argument('--seed', type=int, default=0)
    args = ap.parse_args()

    a, _, b = args.pages.partition('-')
    rng = (int(a), int(b or a))
    build(args.book, args.cd_dir, args.refs, args.out, rng,
          shuffle_ref=not args.no_shuffle_ref, seed=args.seed,
          limit=args.limit, use_onnx=not args.no_onnx)


if __name__ == '__main__':
    main()
