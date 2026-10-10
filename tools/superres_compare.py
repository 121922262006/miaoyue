# -*- coding: utf-8 -*-
"""对比超分开/关两张截图：边缘能量（拉普拉斯均值）、灰度相关，并输出并排放大图。

用法: python superres_compare.py <开.png> <关.png> <输出对比图.png>

★ 裁剪区域按**图片尺寸的比例**算，不写死像素：模拟器是 1280×720、手机是 1080×2388，
  写死坐标会把手机截图的"对比区"整个裁到屏幕外（第一版就是这样，比例全错）。
"""
import sys

import numpy as np
from PIL import Image


def gray(path, box):
    im = Image.open(path).convert('RGB').crop(box)
    a = np.asarray(im, dtype=np.float64)
    return (0.299 * a[:, :, 0] + 0.587 * a[:, :, 1] + 0.114 * a[:, :, 2])


def laplacian(g):
    # 4 邻域拉普拉斯
    out = np.zeros_like(g)
    out[1:-1, 1:-1] = (4 * g[1:-1, 1:-1] - g[:-2, 1:-1] - g[2:, 1:-1]
                       - g[1:-1, :-2] - g[1:-1, 2:])
    return out


def edge_energy(g):
    return float(np.mean(np.abs(laplacian(g))))


def page_box(w, h):
    """只比"页面"区域：去掉顶部状态栏（约 8%）与底部按钮条（约 15%）。"""
    return (0, int(h * 0.08), w, int(h * 0.85))


def pixel_diff(a_path, b_path):
    """逐像素对比两张截图（验证"分块渲染 = 整页渲染"用）。

    有接缝时会在**固定间隔的行**上出现明显差异；逐像素一致则说明分块的 halo 够用。
    """
    a = np.asarray(Image.open(a_path).convert('RGB'), dtype=np.int16)
    b = np.asarray(Image.open(b_path).convert('RGB'), dtype=np.int16)
    if a.shape != b.shape:
        print('尺寸不同：%s vs %s' % (a.shape, b.shape))
        return
    d = np.abs(a - b).max(axis=2)                      # 每像素取通道差的最大值
    print('逐像素差：均值 %.4f  最大 %d  完全相同的像素 %.2f%%'
          % (d.mean(), d.max(), (d == 0).mean() * 100))
    rows = d.mean(axis=1)
    worst = np.argsort(rows)[::-1][:6]
    print('差异最大的行：' + ', '.join('y=%d(%.2f)' % (int(y), rows[y]) for y in sorted(worst)))
    cols = d.mean(axis=0)
    print('差异最大的列：' + ', '.join('x=%d(%.2f)' % (int(x), cols[x])
                                  for x in sorted(np.argsort(cols)[::-1][:3])))


def main():
    on, off, out = sys.argv[1], sys.argv[2], sys.argv[3]
    if len(sys.argv) > 4 and sys.argv[4] == 'pixel':
        pixel_diff(on, off)
        return
    W, H = Image.open(on).size
    box = page_box(W, H)
    a = gray(on, box)
    b = gray(off, box)
    ea, eb = edge_energy(a), edge_energy(b)
    # 灰度相关：确认两张图内容/位置一致（没有跳版）
    ca, cb = a - a.mean(), b - b.mean()
    corr = float((ca * cb).sum() / np.sqrt((ca * ca).sum() * (cb * cb).sum()))
    print('图片 %dx%d，对比区域 %s' % (W, H, box))
    print('边缘能量  开(GPU/AI) = %.4f   关 = %.4f   变化 = %+.1f%%' % (ea, eb, (ea / eb - 1) * 100))
    print('灰度相关(布局一致度) = %.4f' % corr)
    # 并排：页面中央偏上的一块区域放大 2 倍，左右对照（避开边缘 UI）
    c = (int(W * 0.26), int(H * 0.10), int(W * 0.56), int(H * 0.34))
    left = Image.open(on).convert('RGB').crop(c).resize(((c[2] - c[0]) * 2, (c[3] - c[1]) * 2), Image.NEAREST)
    right = Image.open(off).convert('RGB').crop(c).resize(left.size, Image.NEAREST)
    canvas = Image.new('RGB', (left.width * 2 + 12, left.height), 'white')
    canvas.paste(left, (0, 0))
    canvas.paste(right, (left.width + 12, 0))
    canvas.save(out)
    print('对比图: %s（左=开，右=关）' % out)


if __name__ == '__main__':
    main()
