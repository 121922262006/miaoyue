# -*- coding: utf-8 -*-
"""对比超分开/关两张截图：边缘能量（拉普拉斯均值）、灰度相关，并输出并排放大图。

用法: python cmp_superres.py <开.png> <关.png> <输出对比图.png>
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


def main():
    on, off, out = sys.argv[1], sys.argv[2], sys.argv[3]
    # 只比"页面"区域：去掉顶部状态栏与底部导航/按钮条
    box = (0, 40, 1280, 620)
    a = gray(on, box)
    b = gray(off, box)
    ea, eb = edge_energy(a), edge_energy(b)
    # 灰度相关：确认两张图内容/位置一致（没有跳版）
    ca, cb = a - a.mean(), b - b.mean()
    corr = float((ca * cb).sum() / np.sqrt((ca * ca).sum() * (cb * cb).sum()))
    print('区域 %s' % (box,))
    print('边缘能量  开(GPU/M) = %.4f   关 = %.4f   变化 = %+.1f%%' % (ea, eb, (ea / eb - 1) * 100))
    print('灰度相关(布局一致度) = %.4f' % corr)
    # 并排：同一块区域放大 2 倍，左右对照
    c = (330, 60, 700, 300)
    left = Image.open(on).convert('RGB').crop(c).resize(((c[2] - c[0]) * 2, (c[3] - c[1]) * 2), Image.NEAREST)
    right = Image.open(off).convert('RGB').crop(c).resize(left.size, Image.NEAREST)
    canvas = Image.new('RGB', (left.width * 2 + 12, left.height), 'white')
    canvas.paste(left, (0, 0))
    canvas.paste(right, (left.width + 12, 0))
    canvas.save(out)
    print('对比图: %s（左=开，右=关）' % out)


if __name__ == '__main__':
    main()
