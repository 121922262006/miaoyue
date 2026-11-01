# -*- coding: utf-8 -*-
"""造「结构压力页」—— 每种只压一个结构，并且**带精确的线掩码**。

## 为什么需要它（比真页强在哪）

真页只能量**聚合指标**（`bleed` / `edgeAlign` / `meanC`），回答不了
"到底哪一类线没去干净"。而线条去色的判据是 `detail = 局部均值 − 本像素亮度`，
它会不会误伤平涂、能不能抓到水平线、网点会不会被当成线 —— 这些都需要
**知道每个像素是不是线**才能算准。

这里画的每一根线都记进掩码，于是可以算：

    decolor 率 = 1 − 上色后的线上彩度 / 上色前的线上彩度      （越高越好）
    keep   率 = 上色后的平涂彩度 / 上色前的平涂彩度            （应 ≈ 1）

## 18 种结构（`KINDS`）

覆盖"漫画页上真实存在、而判据可能踩坑"的形态：对话框、分格线、交叉排线、
网点、**中灰草稿线**（本次要修的那个）、水平/垂直细线、渐变、纯黑块、
放射速度线、发丝、文字、粗边框、纯白、浅色平涂、中灰平涂、抗锯齿线、扫描噪声。

## 用法

    python tools/gen_stress_pages.py                # 生成到 tools/stress_pages/
    python tools/gen_stress_pages.py --sheet        # 顺带拼一张总览图
"""
import argparse
import math
import os
import random

import numpy as np
from PIL import Image, ImageDraw

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "stress_pages")

W, H = 832, 1216          # 与 real_samples_gen 同比例，方便和真页混着跑
S = 2                     # 超采样倍数（画完再缩，线才有抗锯齿）


def _canvas(bg):
    """返回 (灰度画布, 掩码画布)，都按 S 倍放大。"""
    g = Image.new("L", (W * S, H * S), bg)
    m = Image.new("L", (W * S, H * S), 0)
    return g, m


def _line(dg, dm, xy, width, val):
    """画一根线：同时画进灰度图和掩码。"""
    dg.line(xy, fill=val, width=width * S, joint="curve")
    dm.line(xy, fill=255, width=width * S, joint="curve")


def _ellipse(dg, dm, box, width, val, fill=None):
    b = [box[0] * S, box[1] * S, box[2] * S, box[3] * S]
    dg.ellipse(b, outline=val, width=width * S, fill=fill)
    dm.ellipse(b, outline=255, width=width * S)


def _rect(dg, dm, box, width, val, fill=None):
    b = [box[0] * S, box[1] * S, box[2] * S, box[3] * S]
    dg.rectangle(b, outline=val, width=width * S, fill=fill)
    dm.rectangle(b, outline=255, width=width * S)


# ───────────────────────── 18 种结构 ─────────────────────────

def k01_bubble():
    """对话框页：白纸 + 椭圆气泡（2px 边框）+ 文字块 + 分格线。"""
    g, m = _canvas(250)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _line(dg, dm, [(0, 500), (W, 500)], 4, 20)
    _line(dg, dm, [(416, 0), (416, 500)], 3, 20)
    _ellipse(dg, dm, (80, 90, 700, 430), 2, 30, fill=255)
    rnd = random.Random(1)
    for r in range(8):
        y = 150 + r * 30
        x = 140
        while x < 620:
            w = rnd.randint(10, 26)
            _rect(dg, dm, (x, y, x + w, y + 12), 1, 40, fill=40)
            x += w + 8
    return g, m


def k02_grid():
    """分格：粗细混合的分格线（1/3/6 px），格内不同浅灰平涂。"""
    g, m = _canvas(245)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _rect(dg, dm, (2, 2, W - 3, H - 3), 6, 15)
    for y, w in ((400, 3), (800, 3)):
        _line(dg, dm, [(0, y), (W, y)], w, 15)
    _line(dg, dm, [(420, 0), (420, 400)], 3, 15)
    _line(dg, dm, [(300, 400), (300, H)], 3, 15)
    dg.rectangle([430 * S, 10 * S, 820 * S, 390 * S], fill=238)
    dg.rectangle([10 * S, 410 * S, 290 * S, 790 * S], fill=232)
    return g, m


def k03_hatch():
    """交叉排线：三段不同密度（间距 6 / 10 / 16），45° 与 135° 叠加。"""
    g, m = _canvas(248)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    for i, (y0, y1, step) in enumerate(((40, 400, 6), (420, 800, 10), (820, 1180, 16))):
        for x in range(-H, W + H, step):
            _line(dg, dm, [(x, y0), (x + (y1 - y0), y1)], 1, 40 + i * 20)
        if i < 2:
            for x in range(-H, W + H, step * 2):
                _line(dg, dm, [(x, y1), (x + (y1 - y0), y0)], 1, 60 + i * 20)
    return g, m


def k04_tone():
    """网点：左半浅（r=1.1/间距 6），右半深（r=1.9/间距 6）。"""
    g, m = _canvas(248)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    for y in range(0, H, 6):
        for x in range(0, W, 6):
            r = 1.1 if x < W // 2 else 1.9
            _ellipse(dg, dm, (x - r, y - r, x + r, y + r), 1, 30, fill=30)
    return g, m


def k05_draft():
    """★ 中灰草稿线：Y=150 的线画在 Y=230 的底上（本次要修的核心形态）。"""
    g, m = _canvas(230)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _ellipse(dg, dm, (240, 200, 600, 700), 2, 150)          # 脸
    _line(dg, dm, [(300, 380), (360, 400)], 2, 150)          # 眉
    _line(dg, dm, [(470, 380), (530, 400)], 2, 150)
    _ellipse(dg, dm, (330, 430, 380, 470), 2, 150)           # 眼
    _ellipse(dg, dm, (450, 430, 500, 470), 2, 150)
    _line(dg, dm, [(360, 560), (480, 560)], 2, 150)          # 嘴
    _line(dg, dm, [(240, 700), (200, 900)], 2, 150)          # 肩
    _line(dg, dm, [(600, 700), (640, 900)], 2, 150)
    for i in range(12):                                       # 头发草稿线
        _line(dg, dm, [(250 + i * 28, 210), (230 + i * 30, 150)], 1, 150)
    return g, m


def k06_thin_h():
    """水平细线（1px）：上半间距 12、下半 24 —— 专测**纵向**窗口。"""
    g, m = _canvas(235)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    for y in range(20, 600, 12):
        _line(dg, dm, [(20, y), (W - 20, y)], 1, 120)
    for y in range(620, 1200, 24):
        _line(dg, dm, [(20, y), (W - 20, y)], 1, 120)
    return g, m


def k07_thin_v():
    """垂直细线（1px）：左半间距 12、右半 24 —— 专测**横向**窗口。"""
    g, m = _canvas(235)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    for x in range(20, W // 2, 12):
        _line(dg, dm, [(x, 20), (x, H - 20)], 1, 120)
    for x in range(W // 2 + 12, W - 20, 24):
        _line(dg, dm, [(x, 20), (x, H - 20)], 1, 120)
    return g, m


def k08_gradient():
    """亮→暗渐变背景 + 一根暗线：验证"整体偏暗的区域不被误判成线"。"""
    a = np.tile(np.linspace(250, 55, H, dtype=np.float32)[:, None], (1, W))
    g = Image.fromarray(a.astype(np.uint8), "L").resize((W * S, H * S), Image.NEAREST)
    m = Image.new("L", (W * S, H * S), 0)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _line(dg, dm, [(0, 600), (W, 600)], 2, 30)
    _ellipse(dg, dm, (300, 300, 540, 520), 2, 30)
    return g, m


def k09_darkblock():
    """纯黑块（Y=18）+ 内部 1px 亮线：黑块内部 `detail≈0`，不该被去色/加色。"""
    g, m = _canvas(250)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _rect(dg, dm, (60, 60, W - 60, 700), 4, 18, fill=18)
    for i in range(10):
        _line(dg, dm, [(100, 140 + i * 55), (W - 100, 140 + i * 55)], 1, 110)
    _rect(dg, dm, (60, 800, W - 60, 1150), 3, 30)
    return g, m


def k10_speed():
    """放射速度线：从中心向外，亮度 40~200 随机 —— 线的形状不再是直线。"""
    g, m = _canvas(252)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    rnd = random.Random(7)
    cx, cy = W // 2, H // 2
    for i in range(220):
        a0 = rnd.uniform(0, 2 * math.pi)
        r0 = rnd.uniform(60, 200)
        r1 = rnd.uniform(700, 1400)
        v = rnd.randint(40, 200)
        _line(dg, dm, [(cx + r0 * math.cos(a0), cy + r0 * math.sin(a0)),
                       (cx + r1 * math.cos(a0), cy + r1 * math.sin(a0))], 1, v)
    return g, m


def k11_hair():
    """密集发丝：120 条弯曲细线，亮度 60~160（中灰为主）。"""
    g, m = _canvas(240)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    rnd = random.Random(11)
    for i in range(120):
        x0 = rnd.uniform(40, W - 40)
        y0 = rnd.uniform(60, 300)
        pts = [(x0, y0)]
        x, y = x0, y0
        for _ in range(14):
            x += rnd.uniform(-14, 14)
            y += rnd.uniform(30, 60)
            pts.append((x, y))
        _line(dg, dm, pts, 1, rnd.randint(60, 160))
    return g, m


def k12_text():
    """文字页：大量 3~5px 高的小字块 + 两个大拟声词。"""
    g, m = _canvas(252)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    rnd = random.Random(3)
    for col in range(6):
        x = 40 + col * 130
        y = 60
        while y < 1150:
            h = rnd.randint(3, 5)
            w = rnd.randint(20, 90)
            _rect(dg, dm, (x, y, x + w, y + h), 1, 35, fill=35)
            y += h + rnd.randint(4, 10)
    for (cx, cy) in ((300, 300), (560, 900)):
        _ellipse(dg, dm, (cx - 90, cy - 70, cx + 90, cy + 70), 6, 25)
        _line(dg, dm, [(cx - 60, cy), (cx + 60, cy)], 4, 25)
    return g, m


def k13_border():
    """粗黑外框（8px）+ 细内框（2px）+ 四角标记。"""
    g, m = _canvas(250)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _rect(dg, dm, (0, 0, W - 1, H - 1), 8, 12)
    _rect(dg, dm, (40, 40, W - 41, H - 41), 2, 12)
    for (x, y) in ((40, 40), (W - 41, 40), (40, H - 41), (W - 41, H - 41)):
        _line(dg, dm, [(x - 25, y), (x + 25, y)], 1, 12)
        _line(dg, dm, [(x, y - 25), (x, y + 25)], 1, 12)
    return g, m


def k14_white():
    """纯白页：几乎没线 —— 纸白保护 + 线条去色都不该有任何动作。"""
    g, m = _canvas(255)
    return g, m


def k15_pastel():
    """浅色平涂（Y=238）+ 很浅的线（Y=210）—— 低于纸白阈值，颜色必须保住。"""
    g, m = _canvas(238)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    for i in range(6):
        _ellipse(dg, dm, (80 + i * 20, 100 + i * 160, 700 - i * 20, 320 + i * 160), 2, 210)
    return g, m


def k16_midgray():
    """中灰平涂（Y=140，与线同亮度）+ 稍暗的线（Y=100）—— 只能靠局部对比度分开。"""
    g, m = _canvas(140)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _ellipse(dg, dm, (200, 200, 640, 700), 2, 100)
    _line(dg, dm, [(280, 420), (360, 440)], 2, 100)
    _line(dg, dm, [(480, 420), (560, 440)], 2, 100)
    _line(dg, dm, [(360, 560), (480, 560)], 2, 100)
    for i in range(20):
        _line(dg, dm, [(60 + i * 38, 900), (60 + i * 38, 1160)], 1, 100)
    return g, m


def k17_antialias():
    """抗锯齿细线（0.6px 画在 2 倍画布上 → 缩完是灰色晕边）+ 浅底。"""
    g, m = _canvas(240)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    for x in range(30, W - 30, 9):
        _line(dg, dm, [(x, 40), (x + 200, H - 40)], 1, 90)
    return g, m


def k18_noise():
    """扫描噪声：Y=230 ± σ8 的高斯噪声底 + 细线（Y=120）。"""
    rnd = np.random.RandomState(18)
    a = 230 + rnd.normal(0, 8, (H * S, W * S))
    g = Image.fromarray(np.clip(a, 0, 255).astype(np.uint8), "L")
    m = Image.new("L", (W * S, H * S), 0)
    dg, dm = ImageDraw.Draw(g), ImageDraw.Draw(m)
    _ellipse(dg, dm, (220, 220, 620, 700), 2, 120)
    _line(dg, dm, [(220, 700), (180, 1100)], 2, 120)
    _line(dg, dm, [(620, 700), (660, 1100)], 2, 120)
    return g, m


KINDS = [
    ("k01_bubble", "对话框 + 文字块", k01_bubble),
    ("k02_grid", "分格线（粗细分层）", k02_grid),
    ("k03_hatch", "交叉排线（三种密度）", k03_hatch),
    ("k04_tone", "网点（浅/深两档）", k04_tone),
    ("k05_draft", "★ 中灰草稿线", k05_draft),
    ("k06_thin_h", "水平细线 1px", k06_thin_h),
    ("k07_thin_v", "垂直细线 1px", k07_thin_v),
    ("k08_gradient", "亮→暗渐变", k08_gradient),
    ("k09_darkblock", "纯黑块 + 内部亮线", k09_darkblock),
    ("k10_speed", "放射速度线", k10_speed),
    ("k11_hair", "密集发丝", k11_hair),
    ("k12_text", "文字页 / 拟声词", k12_text),
    ("k13_border", "粗边框 + 内框", k13_border),
    ("k14_white", "纯白页", k14_white),
    ("k15_pastel", "浅色平涂 + 浅线", k15_pastel),
    ("k16_midgray", "中灰平涂 + 暗线", k16_midgray),
    ("k17_antialias", "抗锯齿灰晕线", k17_antialias),
    ("k18_noise", "扫描噪声底", k18_noise),
]


def build(name):
    """生成一页：返回 (灰度 PIL 'L', 线掩码 np.bool_) 都在最终尺寸。"""
    fn = dict((n, f) for n, _, f in KINDS)[name]
    g, m = fn()
    g = g.resize((W, H), Image.LANCZOS)
    # 掩码按"覆盖率 > 25%"判：超采样缩回来以后，1px 线仍然是 1px 而不是 2px
    m = m.resize((W, H), Image.BOX)
    return g, (np.asarray(m, dtype=np.uint8) > 64)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sheet", action="store_true")
    args = ap.parse_args()
    os.makedirs(OUT, exist_ok=True)
    for name, desc, _ in KINDS:
        g, mask = build(name)
        g.save(os.path.join(OUT, name + ".png"))
        Image.fromarray((mask * 255).astype(np.uint8), "L").save(
            os.path.join(OUT, name + "_mask.png"))
        print("%-14s %-22s 线像素 %5.1f%%" % (name, desc, 100 * mask.mean()))

    if args.sheet:
        cols, cell = 6, 200
        rows = (len(KINDS) + cols - 1) // cols
        hh = int(H * cell / W)
        sheet = Image.new("RGB", (cols * cell + 8 * (cols + 1), rows * hh + 8 * (rows + 1)),
                          (28, 28, 30))
        for i, (name, _, _) in enumerate(KINDS):
            g, _ = build(name)
            r, c = divmod(i, cols)
            sheet.paste(g.convert("RGB").resize((cell, hh), Image.LANCZOS),
                        (8 + c * (cell + 8), 8 + r * (hh + 8)))
        p = os.path.join(OUT, "sheet.png")
        sheet.save(p, quality=88)
        print("写入", p, sheet.size)


if __name__ == "__main__":
    main()
