# -*- coding: utf-8 -*-
"""漫画分格：投影统计 + 递归二分，零第三方依赖（只要 numpy/PIL）。

判据从真实页面上量出来（见 docs/评测-20261102-真实分格与逐格上色.md）：
  · 这本漫画格子间是 20px 厚黑隔离带 → 「该行几乎全是墨」
  · 细框线常被人物/气泡压住断成几截 → 「该行/列最长连续暗段够长」
  · 淡出型分隔线（画到一半收笔）→ 「墨+纸≈1」，即该行/列只有墨和纸、没有中间调
  · 画面里的长横线（护墙板、桌沿）暗+纸只有 0.5 左右，且线断断续续 → 被上面三条同时挡掉
  · 白沟槽型排版则单列一条「整行留白且很薄」

递归而非一次切完：框线常常只横跨半个页宽（并排两栏各画各的框）。

用法：
  python tools/panel_split.py 页图.png                 # 打印格子坐标
  python tools/panel_split.py 页图.png --debug 出图.png
  python tools/panel_split.py --dir 页目录 --debug-dir 出图目录
"""
import argparse
import os

import numpy as np
from PIL import Image, ImageDraw

# —— 判定参数 ——————————————————————————————————————————————
DARK = 110           # 灰度低于此值算「墨」
PAPER = 235          # 灰度高于此值算「纸」
DARK_FRAC = 0.88     # 判据①：该行/列几乎全是墨（厚黑隔离带）
RUN_FRAC = 0.55      # 判据②：该行/列存在这么长的连续墨段（完整框线）
BINARY_FRAC = 0.96   # 判据③：墨+纸占比（该行/列没有中间调 → 是线不是画面）
RUN_MIN = 0.25       # 判据③的附加条件：连续墨段至少这么长
GAP_MIN, GAP_MAX = 5, 40   # 判据④：白沟槽的厚度范围
GAP_PAPER = 0.95     # 判据④：白沟槽的纸占比
GAP_CONTENT = 0.05   # 判据④：沟槽两侧 60px 内要有画面（墨占比）
BAND_MAX = 40        # 隔离带最大厚度，超过视为整块黑画面
BAND_GAP = 6         # 合并间距：一条线可能被白点打断
EDGE_GUARD = 8       # 距区域边界这么近的带算外框，不切
MIN_PANEL = 90       # 格子最小边长
MIN_INK = 0.008      # 墨占比低于此值视为空白(纯文字/留白)，不上色


def _runs(mask):
    out, start = [], None
    for i, v in enumerate(mask):
        if v and start is None:
            start = i
        elif not v and start is not None:
            out.append((start, i))
            start = None
    if start is not None:
        out.append((start, len(mask)))
    return out


def max_run(mask, axis):
    """每一行(axis=1)/每一列(axis=0)里最长连续 True 段长度。"""
    m = (mask if axis == 1 else mask.T).astype(np.int8)
    h, w = m.shape
    pad = np.zeros((h, w + 2), np.int8)
    pad[:, 1:w + 1] = m
    d = np.diff(pad, axis=1)
    rs, cs = np.nonzero(d == 1)
    re_, ce = np.nonzero(d == -1)
    if rs.size != re_.size:
        return np.zeros(h, np.int32)
    out = np.zeros(h, np.int32)
    np.maximum.at(out, rs, (ce - cs).astype(np.int32))
    return out


def _seps(gray, axis, allow_binary=True):
    """区域里的切缝位置。axis=0 找横带（按行切），axis=1 找竖带（按列切）。"""
    mask = (gray < DARK) if axis == 0 else (gray < DARK).T     # 墨
    m = mask.mean(axis=1)
    paper = ((gray >= PAPER) if axis == 0 else (gray >= PAPER).T).mean(axis=1)
    run = max_run(mask, 1)
    span = mask.shape[1]
    n = mask.shape[0]
    if n < 2 * MIN_PANEL + 2 * EDGE_GUARD:
        return []

    strong = (m >= DARK_FRAC) | (run >= RUN_FRAC * span)
    if allow_binary:
        # 判据③只在浅层用：淡出型分隔线只出现在整页/大半页尺度，
        # 用到深层会把画面里的长横线（护墙板、桌沿）误当成格线
        strong = strong | ((m + paper >= BINARY_FRAC) & (run >= RUN_MIN * span))

    bands = []
    for a, b in _runs(strong):
        if bands and a - bands[-1][1] <= BAND_GAP:
            bands[-1] = (bands[-1][0], b)
        else:
            bands.append((a, b))

    out = []
    for a, b in bands:
        if b - a > BAND_MAX:
            continue
        if a <= EDGE_GUARD or b >= n - EDGE_GUARD:
            continue
        up, dn = strong[max(0, a - BAND_GAP):a], strong[b:min(n, b + BAND_GAP)]
        if up.any() or dn.any():          # 带外还是线 → 是整块黑区的一部分
            continue
        if run[max(0, a - 40):a].max() < 2 or run[b:min(n, b + 40)].max() < 2:
            continue                       # 带外要有画面
        out.append((a + b) // 2)

    # 判据④：白沟槽。真沟槽两侧是「有框线的格子边」，
    # 而画面里的白墙/白背景上下也是白的，所以必须要求两侧紧邻处有框线。
    white = (paper >= GAP_PAPER) & (m <= 0.02)
    for a, b in _runs(white):
        if not (GAP_MIN <= b - a <= GAP_MAX):
            continue
        if a <= EDGE_GUARD or b >= n - EDGE_GUARD:
            continue
        above = m[max(0, a - 5):a]
        below = m[b:min(n, b + 5)]
        if above.size == 0 or below.size == 0:
            continue
        if above.max() < 0.5 or below.max() < 0.5:      # 两侧都要有框线
            continue
        out.append((a + b) // 2)

    out.sort()
    dedup = []
    for c in out:
        if not dedup or c - dedup[-1] > 12:
            dedup.append(c)
    return dedup


def _split(box, gray, depth=0, axis=0, log=None):
    x0, y0, x1, y1 = box
    if depth > 4 or (x1 - x0) < 2 * MIN_PANEL or (y1 - y0) < 2 * MIN_PANEL:
        return [box]

    sub = gray[y0:y1, x0:x1]
    allow_binary = depth <= 1
    cuts = _seps(sub, axis, allow_binary)
    if not cuts:
        axis = 1 - axis
        cuts = _seps(sub, axis, allow_binary)
        if not cuts:
            return [box]

    lo = y0 if axis == 0 else x0
    hi = y1 if axis == 0 else x1
    pieces, prev = [], lo
    for c in cuts:
        pos = lo + c
        if pos - prev >= MIN_PANEL:
            pieces.append((prev, pos))
        prev = pos
    if hi - prev >= MIN_PANEL:
        pieces.append((prev, hi))
    if len(pieces) <= 1:
        return [box]

    if log is not None:
        log.append('%s%s切 → %d 块' % ('  ' * depth, '横' if axis == 0 else '竖', len(pieces)))

    out = []
    for a, b in pieces:
        sub_box = (x0, a, x1, b) if axis == 0 else (a, y0, b, y1)
        out.extend(_split(sub_box, gray, depth + 1, 1 - axis, log))
    out.sort(key=lambda bb: (bb[1] // 40, bb[0]))
    return out


def find_panels(rgb, min_ink=MIN_INK, log=None):
    """页图 → [(x0,y0,x1,y1)]，已剔除空白格。"""
    gray = np.asarray(Image.fromarray(rgb).convert('L'), np.float64)
    dark = gray < DARK
    boxes = _split((0, 0, rgb.shape[1], rgb.shape[0]), gray, 0, 0, log)
    kept = []
    for b in boxes:
        x0, y0, x1, y1 = b
        if x1 - x0 < MIN_PANEL or y1 - y0 < MIN_PANEL:
            continue
        if dark[y0:y1, x0:x1].mean() < min_ink:
            continue
        kept.append(b)
    return kept


def draw_debug(rgb, boxes, path):
    im = Image.fromarray(rgb).convert('RGB')
    d = ImageDraw.Draw(im)
    for i, (x0, y0, x1, y1) in enumerate(boxes):
        d.rectangle([x0, y0, x1 - 1, y1 - 1], outline=(255, 0, 0), width=4)
        d.text((x0 + 8, y0 + 16), str(i + 1), fill=(255, 0, 0))
    im.save(path)


def load_page(path):
    return np.asarray(Image.open(path).convert('RGB'), np.uint8)


def load_page_bytes(data):
    """从 CBZ 里读出的字节流直接解出 RGB 数组。"""
    import io
    return np.asarray(Image.open(io.BytesIO(data)).convert('RGB'), np.uint8)


def _report(rgb, boxes, debug_path=None):
    print('页 %dx%d → %d 格' % (rgb.shape[1], rgb.shape[0], len(boxes)))
    for i, (x0, y0, x1, y1) in enumerate(boxes):
        w, h = x1 - x0, y1 - y0
        print('  #%-2d x=%3d y=%3d  %3dx%-3d  宽高比 %.2f  占页 %.1f%%'
              % (i + 1, x0, y0, w, h, w / h, w * h / (rgb.shape[0] * rgb.shape[1]) * 100))
    if debug_path:
        draw_debug(rgb, boxes, debug_path)
        print('调试图 → %s' % debug_path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('page', nargs='?')
    ap.add_argument('--dir')
    ap.add_argument('--debug')
    ap.add_argument('--debug-dir')
    ap.add_argument('--min-ink', type=float, default=MIN_INK)
    args = ap.parse_args()

    if args.dir:
        names = sorted(f for f in os.listdir(args.dir)
                       if f.lower().endswith(('.webp', '.png', '.jpg', '.jpeg')))
        if args.debug_dir:
            os.makedirs(args.debug_dir, exist_ok=True)
        counts = []
        for n in names:
            rgb = load_page(os.path.join(args.dir, n))
            log = []
            boxes = find_panels(rgb, args.min_ink, log)
            counts.append(len(boxes))
            print('%-10s %2d 格  %dx%d  %s' % (n, len(boxes), rgb.shape[1], rgb.shape[0],
                                               ' | '.join('%dx%d' % (b[2]-b[0], b[3]-b[1]) for b in boxes)))
            if args.debug_dir:
                draw_debug(rgb, boxes, os.path.join(args.debug_dir, os.path.splitext(n)[0] + '_dbg.png'))
        c = np.array(counts)
        print('\n页数 %d  每页格数 均值 %.2f 中位 %d 最少 %d 最多 %d'
              % (len(c), c.mean(), int(np.median(c)), c.min(), c.max()))
        return

    if not args.page:
        ap.error('给一个页图，或用 --dir 跑整个目录')
    rgb = load_page(args.page)
    _report(rgb, find_panels(rgb, args.min_ink), args.debug)


if __name__ == '__main__':
    main()
