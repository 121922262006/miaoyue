# -*- coding: utf-8 -*-
"""生成「OCR 友好」的三页日文测试包（模拟器端到端实测用）。

每页 3 句、横排、字号 64、留足边距 —— 目的只有一个：
让 ML Kit 把字认对，把变量收敛到「本地 LLM 翻译」这一环上。

句子取自 tools/ab_bench.py 的 10 句题库（已离线 A/B 过），
三页合起来正好覆盖：专有名词、口语、拟声词、固定搭配。

用法: python make_jp_clean3.py <输出 cbz 路径>
"""
import sys, zipfile, io
from PIL import Image, ImageDraw, ImageFont

W, H = 1200, 1800

PAGES = [
    ['佐藤さん、ちょっと来てくれないか。', 'おはよう。どこへ行くの？', 'それはひみつだよ。'],
    ['また負けた…くやしい。', '練習すれば勝てるようになるよ。', 'まずい、見つかった。'],
    ['ドドドド…', '必勝だ！', '今日はいい天気だね。'],
]


def font(size):
    for p in (r'C:\Windows\Fonts\msgothic.ttc', r'C:\Windows\Fonts\msmincho.ttc'):
        try:
            return ImageFont.truetype(p, size)
        except Exception:
            continue
    raise SystemExit('找不到日文字体（msgothic.ttc）')


def bubble(d, x, y, w, h):
    d.ellipse([x, y, x + w, y + h], fill='white', outline='black', width=5)


def render(texts):
    im = Image.new('RGB', (W, H), 'white')
    d = ImageDraw.Draw(im)
    d.rectangle([8, 8, W - 8, H - 8], outline='black', width=6)
    f = font(64)
    boxes = [(640, 170, 480, 330), (80, 640, 520, 330), (600, 1120, 500, 330)]
    for (bx, by, bw, bh), t in zip(boxes, texts):
        bubble(d, bx, by, bw, bh)
        lines = [t[i:i + 14] for i in range(0, len(t), 14)]
        ty = by + bh // 2 - len(lines) * 38
        for ln in lines:
            tw = d.textlength(ln, font=f)
            d.text((bx + (bw - tw) / 2, ty), ln, font=f, fill='black')
    buf = io.BytesIO()
    im.save(buf, 'JPEG', quality=92)
    return buf.getvalue()


def main(out):
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        for i, texts in enumerate(PAGES):
            z.writestr('%03d.jpg' % i, render(texts))
    print('wrote', out)


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else 'jp_clean3.cbz')
