# -*- coding: utf-8 -*-
"""生成「喵阅」的启动图标。

产出：
  mipmap-*/ic_launcher.png            传统图标（珊瑚橘圆角方 + 白猫头）
  mipmap-*/ic_launcher_round.png      圆形版本（部分启动器用）
  mipmap-*/ic_launcher_foreground.png 自适应图标前景（透明底白猫，留在安全区内）
另外由 XML 提供自适应图标的背景与组合方式。
"""
import os
from PIL import Image, ImageDraw

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
RES = os.path.join(ROOT, 'app', 'src', 'main', 'res')

CORAL = (255, 122, 89, 255)
CORAL_DEEP = (232, 92, 58, 255)
WHITE = (255, 255, 255, 255)

SS = 4  # 超采样倍数，画完再缩小，边缘更干净


def draw_cat(d, cx, cy, span, body=WHITE, eye=CORAL):
    """在 (cx,cy) 为中心、总宽约 span 的范围内画一个猫头。"""
    u = span / 100.0          # 相对单位

    def X(v): return cx + v * u
    def Y(v): return cy + v * u

    # 耳朵（先画，头部会盖住下半截）
    d.polygon([(X(-30), Y(-18)), (X(-24), Y(-48)), (X(-4), Y(-24))], fill=body)
    d.polygon([(X(30), Y(-18)), (X(24), Y(-48)), (X(4), Y(-24))], fill=body)

    # 头
    d.ellipse([X(-34), Y(-26), X(34), Y(36)], fill=body)

    # 眼睛
    d.ellipse([X(-20), Y(-4), X(-8), Y(10)], fill=eye)
    d.ellipse([X(8), Y(-4), X(20), Y(10)], fill=eye)

    # 鼻子（小三角）
    d.polygon([(X(-6), Y(20)), (X(6), Y(20)), (X(0), Y(28))], fill=eye)


def rounded_bg(size, radius_ratio=0.22, gradient=True):
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    grad = Image.new('RGBA', (size, size), CORAL)
    if gradient:
        px = grad.load()
        for y in range(size):
            for x in range(0, size, 2):
                t = (x + y) / (2.0 * size)
                c = tuple(int(CORAL[i] + (CORAL_DEEP[i] - CORAL[i]) * t) for i in range(3)) + (255,)
                px[x, y] = c
                if x + 1 < size:
                    px[x + 1, y] = c
    mask = Image.new('L', (size, size), 0)
    ImageDraw.Draw(mask).rounded_rectangle([0, 0, size - 1, size - 1],
                                           radius=int(size * radius_ratio), fill=255)
    img.paste(grad, (0, 0), mask)
    return img


def circle_bg(size):
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    grad = Image.new('RGBA', (size, size), CORAL)
    px = grad.load()
    for y in range(size):
        for x in range(0, size, 2):
            t = (x + y) / (2.0 * size)
            c = tuple(int(CORAL[i] + (CORAL_DEEP[i] - CORAL[i]) * t) for i in range(3)) + (255,)
            px[x, y] = c
            if x + 1 < size:
                px[x + 1, y] = c
    mask = Image.new('L', (size, size), 0)
    ImageDraw.Draw(mask).ellipse([0, 0, size - 1, size - 1], fill=255)
    img.paste(grad, (0, 0), mask)
    return img


def legacy_icon(size, round_icon=False):
    n = size * SS
    bg = circle_bg(n) if round_icon else rounded_bg(n)
    layer = Image.new('RGBA', (n, n), (0, 0, 0, 0))
    draw_cat(ImageDraw.Draw(layer), n / 2.0, n * 0.53, n * 0.60)
    out = Image.alpha_composite(bg, layer)
    return out.resize((size, size), Image.LANCZOS)


def adaptive_foreground(size):
    """自适应图标前景：内容要留在中间 ~66% 的安全区里，四周留白。"""
    n = size * SS
    layer = Image.new('RGBA', (n, n), (0, 0, 0, 0))
    draw_cat(ImageDraw.Draw(layer), n / 2.0, n * 0.52, n * 0.44)
    return layer.resize((size, size), Image.LANCZOS)


DENSITIES = {'mdpi': 48, 'hdpi': 72, 'xhdpi': 96, 'xxhdpi': 144, 'xxxhdpi': 192}
FG_DENSITIES = {'mdpi': 108, 'hdpi': 162, 'xhdpi': 216, 'xxhdpi': 324, 'xxxhdpi': 432}


def save(img, folder, name):
    d = os.path.join(RES, 'mipmap-' + folder)
    os.makedirs(d, exist_ok=True)
    img.save(os.path.join(d, name), 'PNG', optimize=True)


for folder, px in DENSITIES.items():
    save(legacy_icon(px), folder, 'ic_launcher.png')
    save(legacy_icon(px, round_icon=True), folder, 'ic_launcher_round.png')
    print('mipmap-%-8s ic_launcher.png / ic_launcher_round.png  %dpx' % (folder, px))

for folder, px in FG_DENSITIES.items():
    save(adaptive_foreground(px), folder, 'ic_launcher_foreground.png')
    print('mipmap-%-8s ic_launcher_foreground.png  %dpx' % (folder, px))

# 预览一张 192px 的，方便肉眼确认
save(legacy_icon(192), 'xxxhdpi', '_preview.png')
print('done')
