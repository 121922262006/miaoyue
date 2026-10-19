# -*- coding: utf-8 -*-
"""生成「OCR 友好」的日文测试页（对比不同模型译文质量用）。

与 make_jp_test.py 的区别：
- 字号 64、行距宽松（原版 44/52，ML Kit 误读率高）
- 横排多行（原版是逐字符伪竖排，OCR 容易把列读串）
- 文本固定为 3 句常用对白，便于 Qwen / Sakura 同题对比

用法: python make_jp_test_clean.py <输出目录>
"""
import os, sys, zipfile
from PIL import Image, ImageDraw, ImageFont

W, H = 1200, 1800

TEXTS = [
    '佐藤さん、ちょっと来てくれないか。',
    'おはよう。どこへ行くの？',
    'それはひみつだよ。',
]


def font(size):
    for p in (r'C:\Windows\Fonts\msgothic.ttc', r'C:\Windows\Fonts\msmincho.ttc'):
        if os.path.exists(p):
            return ImageFont.truetype(p, size)
    raise SystemExit('找不到日文字体（msgothic.ttc）')


def bubble(d, x, y, w, h):
    d.ellipse([x, y, x + w, y + h], fill='white', outline='black', width=5)


def main(out_dir):
    os.makedirs(out_dir, exist_ok=True)
    im = Image.new('RGB', (W, H), 'white')
    d = ImageDraw.Draw(im)
    d.rectangle([8, 8, W - 8, H - 8], outline='black', width=6)

    f = font(64)
    # 三个气泡：上右、中左、下右（留足边距，避免 OCR 把相邻气泡串起来）
    boxes = [(640, 170, 480, 330), (80, 640, 520, 330), (600, 1120, 500, 330)]
    for (bx, by, bw, bh), t in zip(boxes, TEXTS):
        bubble(d, bx, by, bw, bh)
        # 横排两行（按 14 字断行）
        lines = [t[i:i + 14] for i in range(0, len(t), 14)]
        ty = by + bh // 2 - len(lines) * 38
        for ln in lines:
            tw = d.textlength(ln, font=f)
            d.text((bx + (bw - tw) / 2, ty), ln, font=f, fill='black')
            ty += 76

    d.text((60, H - 120), 'JP TEST CLEAN', font=font(40), fill='#888888')

    jpg = os.path.join(out_dir, '_clean_p1.jpg')
    im.save(jpg, quality=95)
    cbz = os.path.join(out_dir, 'jp_clean.cbz')
    with zipfile.ZipFile(cbz, 'w', zipfile.ZIP_STORED) as z:
        z.write(jpg, '001.jpg')
    os.remove(jpg)
    print('OK', cbz)


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else '.')
