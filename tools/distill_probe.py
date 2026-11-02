# -*- coding: utf-8 -*-
"""c 的前置判断 v2：现有管线的错误是「整体偏色」还是「局部错位」。

v1 用全局平均色相，结论不可用：整体色调偏移会同时打倒所有像素，
看起来像 61% 错色，其实可能只是一个全局旋转。

v2 分开测两件事：
  ① 全局色相偏移 shift —— 对全图求 (教师角 − 学生角) 的圆均值
  ② 扣掉 shift 后还错多少 —— 这就是「颜色归属错」，只能重画
  ③ 逐块最佳旋转角的离散度 —— 各块角度一致=全局偏移；各块乱=局部错位

这决定学生网是「几千参数的颜色旋转」还是「真正的纠色 CNN」。
"""
import os, sys, argparse
import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

from eval_colorize import prep_and_infer, compose_full, ycc_full, CH_HI, circ_mean_deg, ang_diff
from guided_probe import MODEL

BOOK_PAGES = os.path.join(HERE, 'real_book', 'pages')
MIN_CH = 0.05          # 两边彩度都要够，否则色相角是噪声
BLOCK = 64             # 逐块统计的块边长（页像素）


def chroma_hue(img_u8):
    y, cb, cr = ycc_full(img_u8.astype(np.float64))
    return np.hypot(cb, cr), np.arctan2(cr, cb), y


def circ_mean(a):
    return float(np.arctan2(np.sin(a).mean(), np.cos(a).mean()))


def analyse(old_u8, tgt_u8, tag=''):
    ch_o, hu_o, y_o = chroma_hue(old_u8)
    ch_t, hu_t, y_t = chroma_hue(tgt_u8)

    # 只在「双方都有明确颜色」的像素上比较，避免淡色区的角度噪声
    m = (y_t >= 40) & (y_t <= 250) & (ch_t >= CH_HI) & (ch_o >= MIN_CH)
    n = int(m.sum())
    if n < 2000:
        return None

    d_raw = hu_o[m] - hu_t[m]                  # 学生 - 教师
    shift = circ_mean(d_raw)                   # 全局偏移
    # 扣掉全局偏移后的残差（实现上用向量旋转，避免环绕问题）
    corr = np.angle(np.exp(1j * (hu_o[m] - shift)) * np.conj(np.exp(1j * hu_t[m])))
    d_raw_deg = np.degrees(np.abs(np.angle(np.exp(1j * (hu_o[m] - hu_t[m])))))
    d_cor_deg = np.degrees(np.abs(corr))

    # 逐块最佳旋转：把图切 BLOCK 方块，每块求圆均值差
    H, W = old_u8.shape[:2]
    blocks = []
    co, ct = ch_o, ch_t
    for by in range(0, H - BLOCK // 2, BLOCK):
        for bx in range(0, W - BLOCK // 2, BLOCK):
            sl = np.s_[by:by + BLOCK, bx:bx + BLOCK]
            mb = m[sl]
            if mb.sum() < 400:
                continue
            blocks.append(circ_mean(hu_o[sl][mb] - hu_t[sl][mb]))
    blocks = np.array(blocks)
    block_spread = float(np.degrees(np.std(blocks))) if blocks.size >= 4 else float('nan')
    # 块角度对全局 shift 的偏离（这就是「局部错位」的直接度量）
    block_dev = float(np.degrees(np.abs(np.angle(np.exp(1j * (blocks - shift))))).mean()) if blocks.size >= 4 else float('nan')

    return dict(
        tag=tag, n=n,
        shift_deg=float(np.degrees(shift)),
        raw30=float((d_raw_deg <= 30).mean() * 100),
        raw60=float((d_raw_deg <= 60).mean() * 100),
        cor30=float((d_cor_deg <= 30).mean() * 100),
        cor60=float((d_cor_deg <= 60).mean() * 100),
        cor_med=float(np.median(d_cor_deg)),
        blocks=int(blocks.size), block_spread=block_spread, block_dev=block_dev,
        ch_o=float(ch_o[m].mean()), ch_t=float(ch_t[m].mean()),
    )


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--pages', default='5,6,8,10,11,13')
    ap.add_argument('--cd-dir', default=r'C:/Users/17003/AppData/Local/Temp/cr/full')
    ap.add_argument('--out', default=r'C:/Users/17003/AppData/Local/Temp/cr/distill')
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)

    import onnxruntime as ort
    sess = ort.InferenceSession(MODEL, providers=['CPUExecutionProvider'])

    rows = []
    for p in [int(x) for x in args.pages.split(',')]:
        src = os.path.join(BOOK_PAGES, '%02d.webp' % p)
        tpath = os.path.join(args.cd_dir, 'book69_p%03d.png' % p)
        if not (os.path.exists(src) and os.path.exists(tpath)):
            print('  缺件 p%d' % p); continue
        page = np.asarray(Image.open(src).convert('RGB'), np.uint8)
        tgt = np.asarray(Image.open(tpath).convert('RGB'), np.uint8)
        if tgt.shape[:2] != page.shape[:2]:
            tgt = np.asarray(Image.fromarray(tgt).resize((page.shape[1], page.shape[0]), Image.LANCZOS), np.uint8)
        old_small, _ = prep_and_infer(sess, page)
        old = compose_full(page, old_small, None)

        r = analyse(old, tgt, 'p%d' % p)
        if r is None:
            print('  p%d 可比较像素太少' % p); continue
        rows.append(r)
        print('  %-4s 全局偏移%+7.1f° | 30°内 原始%5.1f%%→校正后%5.1f%% | 60°内 %5.1f%%→%5.1f%% | 块角度离散%5.1f° 块偏离全局%5.1f°'
              % (r['tag'], r['shift_deg'], r['raw30'], r['cor30'], r['raw60'], r['cor60'],
                 r['block_spread'], r['block_dev']), flush=True)

    if not rows:
        return
    print('\n==== 汇总（%d 页）====' % len(rows))
    m = lambda k: float(np.nanmean([r[k] for r in rows]))
    print('  全局色相偏移      %+.1f°' % m('shift_deg'))
    print('  60° 内像素占比    原始 %.1f%% → 扣掉全局偏移后 %.1f%%' % (m('raw60'), m('cor60')))
    print('  30° 内像素占比    原始 %.1f%% → 扣掉全局偏移后 %.1f%%' % (m('raw30'), m('cor30')))
    print('  校正后色相差中位  %.1f°' % m('cor_med'))
    print('  逐块角度离散度    std %.1f° / 相对全局 mean|dev| %.1f°' % (m('block_spread'), m('block_dev')))
    print('  彩度             学生 %.3f vs 教师 %.3f（×%.2f）' % (m('ch_o'), m('ch_t'), m('ch_o') / m('ch_t')))

    print('\n判定：')
    gain = m('cor60') - m('raw60')
    if gain > 25:
        print('  → 主要错误是「整体偏色」：一个全局色相旋转即可挽回 %.0f 个百分点的像素。' % gain)
        print('     学生网可以极轻：全局旋转 + 局部小修正，不需要大 CNN。')
    elif m('block_dev') > 25:
        print('  → 主要错误是「局部错位」：逐块角度相对全局偏 %.0f°，颜色归属真的错了。' % m('block_dev'))
        print('     学生网需要空间推理（CNN/U-Net），参数量 0.3~2M。')
    else:
        print('  → 错误量级不大（校正后 60° 内 %.0f%%），任务接近「校色」而不是「纠色」。' % m('cor60'))
    if m('ch_o') / m('ch_t') < 0.8:
        print('  ※ 另有彩度不足问题：学生只有教师的 %.0f%%，需要一并学饱和补偿。' % (m('ch_o') / m('ch_t') * 100))


if __name__ == '__main__':
    main()
