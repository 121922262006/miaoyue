# -*- coding: utf-8 -*-
"""参考页体检：判断一张彩页能不能进「系列级参考册」。

每一条判据都对应一个实测过的失败模式：
  ① 冷调堆积  —— 本书 4 张彩页全冷调，整本上色必然偏冷（灰网点被上蓝）
  ② 淡彩      —— 有效彩度不足，上出来的页发灰
  ③ 无人物    —— 纯场景页学不到「人该是什么色」
  ④ 色相单一  —— 全书只有一种发色，配角一律被刷成同色
  ⑤ 海报/插画风 —— 模型会把整页重绘（我们踩过的蓝脸），参考页应带分格与对话框
  ⑥ 分辨率    —— 太小等于没有细节

用法:
    python tools/ref_audit.py <图片...>            # 单张/多张
    python tools/ref_audit.py --dir <目录>
    python tools/ref_audit.py --book <cbz> --pages 1,67,68,69
    python tools/ref_audit.py --dir <目录> --json out.json
"""
import sys, os, glob, json, zipfile, io
import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)

# —— 判据阈值 ————————————————————————————————————————————————
MIN_LONG_EDGE = 1000      # 长边像素下限
CHROMA_P75_OK = 0.10      # p75 彩度：低于此算淡彩
CHROMA_P75_WEAK = 0.07    # 低于此直接淘汰
SKIN_MIN = 0.010          # 肤色像素占比下限（1%）
HUE_CLUSTER_MIN = 3       # 有意义色相簇数量下限
WARMTH_WARM = 0.012       # cr-cb 均值 > 此值算暖调
WARMTH_COOL = -0.012      # < 此值算冷调
PANEL_MIN = 1             # 至少几格（海报式整页=1）

# 参考册的配额目标（一本 700 页的书想调准颜色，参考册大致需要）
QUOTA = {
    'warm': 3,      # 至少 3 张偏暖
    'neutral': 2,   # 至少 2 张中性
    'cool': 1,      # 冷调最多 1~2 张（现在就是被冷调拖了）
}


def load_any(path):
    """图片路径或 cbz 内条目 → RGB uint8。"""
    if os.path.isfile(path):
        return np.asarray(Image.open(path).convert('RGB'), np.uint8)
    raise IOError(path)


def read_book(book, pages=None):
    """从 cbz 读页，返回 [(标签, rgb)]。pages 为 1-based 列表或 None。"""
    out = []
    z = zipfile.ZipFile(book)
    names = [n for n in sorted(z.namelist())
             if n.lower().endswith(('.jpg', '.jpeg', '.png', '.webp', '.bmp'))]
    if pages:
        for p in pages:
            if 1 <= p <= len(names):
                out.append((os.path.basename(names[p - 1]),
                            np.asarray(Image.open(io.BytesIO(z.read(names[p - 1]))).convert('RGB'), np.uint8)))
    else:
        for n in names:
            out.append((os.path.basename(n),
                        np.asarray(Image.open(io.BytesIO(z.read(n))).convert('RGB'), np.uint8)))
    return out


def ycc(rgb):
    """T.871 全范围 YCbCr，cb/cr 归一化到 ±0.5 量级（与 eval_colorize 一致）。"""
    a = rgb.astype(np.float64)
    r, g, b = a[..., 0] / 255.0, a[..., 1] / 255.0, a[..., 2] / 255.0
    y = 0.299 * r + 0.587 * g + 0.114 * b
    cb = -0.168736 * r - 0.331264 * g + 0.5 * b
    cr = 0.5 * r - 0.418688 * g - 0.081312 * b
    return y * 255.0, cb, cr


def skin_mask(rgb):
    """YCbCr 经典肤色区间（8-bit 尺度换算回来）。"""
    y, cb, cr = ycc(rgb)
    cb8, cr8 = cb * 255 + 128, cr * 255 + 128
    return (y >= 60) & (y <= 250) & (cb8 >= 77) & (cb8 <= 127) & (cr8 >= 133) & (cr8 <= 173)


def hue_clusters(cb, cr, ch, floor=0.004):
    """按色相分 12 个桶，返回占比 >4% 的桶数（彩度加权）。"""
    m = ch > floor
    if m.sum() < 500:
        return 0, []
    h = (np.arctan2(cr[m], cb[m]) + np.pi) / (2 * np.pi)   # 0..1
    w = ch[m]
    hist, edges = np.histogram(h, bins=12, range=(0, 1), weights=w)
    frac = hist / max(hist.sum(), 1e-9)
    keep = [(float(edges[i]), float(frac[i])) for i in range(12) if frac[i] > 0.04]
    return len(keep), [round(f, 3) for _, f in keep]


def audit_one(rgb, tag=''):
    h, w = rgb.shape[:2]
    y, cb, cr = ycc(rgb)
    ch = np.hypot(cb, cr)

    paper = y >= 235
    ink = y < 96
    colored = ch >= 0.020

    # 彩度统计：只看「有内容且不是纯纸」的像素，避免大面积白边拉低
    body = (~paper) & (~ink)
    ch_body = ch[body] if body.sum() > 1000 else ch.ravel()
    p75 = float(np.percentile(ch_body, 75))
    p95 = float(np.percentile(ch_body, 95))
    mean_ch = float(ch_body.mean())

    # 色调：只看有色像素，且排除肤色（肤色天然偏暖，会把场景色温洗掉）
    sm = skin_mask(rgb)
    tone = colored & ~sm
    warmth = float((cr[tone] - cb[tone]).mean()) if tone.sum() > 500 else 0.0
    if warmth > WARMTH_WARM:
        tone_tag = '暖'
    elif warmth < WARMTH_COOL:
        tone_tag = '冷'
    else:
        tone_tag = '中性'

    skin_frac = float(sm.mean())
    nclu, fracs = hue_clusters(cb, cr, ch)

    # 是否漫画页版式：墨线 + 分格 + 对话框
    ink_frac = float(ink.mean())
    panel_n = None
    try:
        import panel_split as PS
        panel_n = len(PS.find_panels(rgb))
    except Exception:
        panel_n = None
    # 对话框近似：大片近白且被墨线围合的连通块，用「近白小区域数」粗代
    paper_frac = float(paper.mean())

    long_edge = max(w, h)
    fails, warns = [], []

    if long_edge < MIN_LONG_EDGE:
        fails.append('分辨率太小(长边%d)' % long_edge)
    if p75 < CHROMA_P75_WEAK:
        fails.append('几乎没有颜色(p75=%.3f)' % p75)
    elif p75 < CHROMA_P75_OK:
        warns.append('偏淡彩(p75=%.3f<%.2f)' % (p75, CHROMA_P75_OK))
    if skin_frac < SKIN_MIN:
        warns.append('几乎无人物(肤色%.2f%%)' % (skin_frac * 100))
    if nclu < HUE_CLUSTER_MIN:
        warns.append('色相单一(%d簇)' % nclu)
    if panel_n is not None and panel_n < PANEL_MIN:
        warns.append('无分格(海报式)')
    if ink_frac < 0.004:
        warns.append('几乎无墨线(疑似纯插画)')
    if paper_frac > 0.80:
        warns.append('大面积留白(%.0f%%)' % (paper_frac * 100))

    grade = 'C' if fails else ('A' if len(warns) == 0 else 'B')

    return dict(
        tag=tag, w=w, h=h, long_edge=long_edge,
        tone=tone_tag, warmth=round(warmth, 4),
        ch_mean=round(mean_ch, 4), ch_p75=round(p75, 4), ch_p95=round(p95, 4),
        skin_pct=round(skin_frac * 100, 2),
        hue_clusters=nclu, hue_fracs=fracs,
        ink_pct=round(ink_frac * 100, 2), paper_pct=round(paper_frac * 100, 1),
        panels=panel_n, grade=grade,
        fails=fails, warns=warns,
    )


def fmt_row(r):
    return ('  %-14s %5dx%-5d %-4s %+6.3f  %.3f %.3f %5.2f%%   %2d   %4.1f%%  %-4s %s %s'
            % (r['tag'][:14], r['w'], r['h'], r['tone'], r['warmth'],
               r['ch_p75'], r['ch_p95'], r['skin_pct'],
               r['hue_clusters'], r['ink_pct'],
               str(r['panels']) if r['panels'] is not None else '-',
               r['grade'],
               ('✗ ' + '; '.join(r['fails'])) if r['fails'] else
               ('△ ' + '; '.join(r['warns'])) if r['warns'] else '✓ 首选'))


def main():
    import argparse
    ap = argparse.ArgumentParser(description='参考页体检')
    ap.add_argument('files', nargs='*', help='图片路径')
    ap.add_argument('--dir', help='图片目录')
    ap.add_argument('--book', help='cbz 文件')
    ap.add_argument('--pages', help='页号，如 1,67,68,69（配合 --book）')
    ap.add_argument('--json', help='把结果写成 JSON')
    args = ap.parse_args()

    items = []
    if args.dir:
        for ext in ('*.png', '*.jpg', '*.jpeg', '*.webp', '*.bmp', '*.PNG', '*.JPG'):
            for p in sorted(glob.glob(os.path.join(args.dir, ext))):
                items.append((os.path.basename(p), load_any(p)))
    if args.book:
        pages = None
        if args.pages:
            pages = [int(x) for x in args.pages.replace(' ', '').split(',') if x]
        items += read_book(args.book, pages)
    for p in args.files:
        items.append((os.path.basename(p), load_any(p)))

    if not items:
        ap.error('没有输入：给文件、--dir 或 --book')

    rows = [audit_one(rgb, tag) for tag, rgb in items]

    print('\n参考页体检  （%d 张）' % len(rows))
    print('  %-14s %-11s %-4s %6s  %5s %5s %6s  %3s  %6s  %-4s %s'
          % ('文件', '尺寸', '色调', '暖度', 'p75彩', 'p95彩', '肤色', '色相簇', '墨线', '格数', '判定'))
    for r in rows:
        print(fmt_row(r))

    # —— 配额盘点 ——————————————————————————————————————————
    a_ok = [r for r in rows if r['grade'] == 'A']
    b_ok = [r for r in rows if r['grade'] == 'B']
    usable = a_ok + b_ok
    warm = [r for r in usable if r['tone'] == '暖']
    neutral = [r for r in usable if r['tone'] == '中性']
    cool = [r for r in usable if r['tone'] == '冷']

    print('\n配额盘点（参考册目标：暖≥%d / 中性≥%d / 冷≤%d）'
          % (QUOTA['warm'], QUOTA['neutral'], QUOTA['cool']))
    for name, lst, need in (('暖调', warm, QUOTA['warm']),
                            ('中性', neutral, QUOTA['neutral']),
                            ('冷调', cool, -1)):
        if need < 0:
            print('  %s %d 张%s' % (name, len(lst), '  ← 偏多，会拖冷整本' if len(lst) > QUOTA['cool'] else ''))
        else:
            print('  %s %d / %d %s' % (name, len(lst), need, '✓' if len(lst) >= need else '← 还缺 %d 张' % (need - len(lst))))

    # 色相覆盖
    total_clu = sum(r['hue_clusters'] for r in usable)
    print('  色相簇合计 %d（%s）' % (total_clu, '够用' if total_clu >= 10 else '偏少，建议补几张发色/服装色差异大的'))

    # 缺什么
    gaps = []
    if len(warm) < QUOTA['warm']:
        gaps.append('偏暖的页（暖光室内、夕阳、肤色偏暖的人物特写）')
    if len(neutral) < QUOTA['neutral']:
        gaps.append('中性白光的页（日间室内、阴天室外）')
    if total_clu < 10:
        gaps.append('色相差异大的页（金/红/棕/绿等不同发色，或大面积鲜艳服装）')
    if not any(r['skin_pct'] >= 3.0 for r in usable):
        gaps.append('人物大特写（肤色占比≥3%，让模型学到准确的肤色）')
    if gaps:
        print('\n下一步该找什么：')
        for g in gaps:
            print('  · ' + g)
    else:
        print('\n配额已满足，可以直接进参考册构建。')

    if args.json:
        with open(args.json, 'w', encoding='utf-8') as f:
            json.dump(rows, f, ensure_ascii=False, indent=2)
        print('\n已写 %s' % args.json)


if __name__ == '__main__':
    main()
