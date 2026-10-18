# -*- coding: utf-8 -*-
"""生成日文竖排对白测试页（真机 OCR/翻译链路用）。

3 页 1200x1800，每页 2~4 个气泡，竖排（右→左列序），
内容覆盖：助词结尾句、专有名词（佐藤さん，配术语表用）、拟声词。
用法: python make_jp_test.py <输出目录>
"""
import os, sys, zipfile
from PIL import Image, ImageDraw, ImageFont

W, H = 1200, 1800


def font(size):
    for p in (r'C:\Windows\Fonts\msgothic.ttc', r'C:\Windows\Fonts\msmincho.ttc',
              r'C:\Windows\Fonts\msyh.ttc'):
        if os.path.exists(p):
            return ImageFont.truetype(p, size)
    raise SystemExit('找不到日文字体（msgothic.ttc）')


def draw_vertical(d, x, y, text, f, fill='black'):
    """竖排：字符从上到下，列满换列（向左）。简单版，不带禁则。"""
    col_h = 420
    cx, cy = x, y
    for ch in text:
        if ch == '\n':
            cx += 56
            cy = y
            continue
        d.text((cx, cy), ch, font=f, fill=fill)
        cy += 52
        if cy - y > col_h:
            cx += 56
            cy = y


def bubble(d, x, y, w, h):
    d.ellipse([x, y, x + w, y + h], fill='white', outline='black', width=5)


def page(idx):
    im = Image.new('RGB', (W, H), 'white')
    d = ImageDraw.Draw(im)
    d.rectangle([8, 8, W - 8, H - 8], outline='black', width=6)
    f = font(44)
    texts = [
        ['佐藤さん、ちょっと来てくれないか。',
         '今日はいい天気だね。'],
        ['必勝だ！',
         'おはよう。どこへ行くの？',
         'それはひみつだよ。'],
        ['また負けた…くやしい。',
         '練習すれば勝てるようになるよ。'],
    ][idx]
    xs = [W - 480, W - 900]
    for i, t in enumerate(texts):
        bx = xs[i % 2]
        by = 200 + (i // 2) * 700 + idx * 60
        bw, bh = 380, 60 + 52 * min(len(t), 8)
        bubble(d, bx, by, bw, min(bh, 620))
        draw_vertical(d, bx + 40, by + 30, t, f)
    d.text((60, H - 120), f'JP TEST P{idx + 1}/3', font=font(40), fill='#888888')
    return im


def main(out_dir):
    os.makedirs(out_dir, exist_ok=True)
    cbz = os.path.join(out_dir, 'jp_test3.cbz')
    with zipfile.ZipFile(cbz, 'w', zipfile.ZIP_STORED) as z:
        for i in range(3):
            p = os.path.join(out_dir, f'p{i + 1}.jpg')
            page(i).save(p, quality=92)
            z.write(p, f'{i:03d}.jpg')
            os.remove(p)
    print('OK', cbz)


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else '.')
