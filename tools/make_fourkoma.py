# -*- coding: utf-8 -*-
"""造「两行四格」漫画，用来验证：
  ① 连续滚动下页与页之间的黑幕（高宽比 1.5 < 2.2，正是普通页漫的区间）
  ② 适宽下对话框被裁出屏幕（细长页，高宽比 2.5）

用法: python make_fourkoma.py <输出目录>
"""
import io
import os
import sys
import zipfile

from PIL import Image, ImageDraw, ImageFont


def font(size):
    for p in (r'C:\Windows\Fonts\msyh.ttc', r'C:\Windows\Fonts\simhei.ttf',
              r'C:\Windows\Fonts\arial.ttf'):
        if os.path.exists(p):
            try:
                return ImageFont.truetype(p, size)
            except Exception:
                pass
    return ImageFont.load_default()


def four_koma(idx, total, w, h, rows=2, cols=2):
    """一页里 rows×cols 个格子；页眉页脚留白，模拟真实漫画的排版。"""
    im = Image.new('RGB', (w, h), 'white')
    d = ImageDraw.Draw(im)
    d.rectangle([10, 10, w - 10, h - 10], outline='black', width=6)

    gap = 24
    top = 90          # 页眉留白（很多漫画页顶部是空的，这也是"黑幕"观感的来源）
    bot = 110         # 页脚留白
    gw = (w - 20 - gap * (cols + 1)) // cols
    gh = (h - top - bot - gap * (rows + 1)) // rows
    bands = ['#FFE8E8', '#E8F4FF', '#E8FFE8', '#FFF6D8', '#F3E8FF', '#E8FFFA']

    for r in range(rows):
        for c in range(cols):
            x0 = 10 + gap + c * (gw + gap)
            y0 = top + gap + r * (gh + gap)
            d.rectangle([x0, y0, x0 + gw, y0 + gh],
                        fill=bands[(idx + r * cols + c) % len(bands)], outline='black', width=4)
            d.text((x0 + 26, y0 + 26), f"第{r + 1}行 第{c + 1}格", font=font(52), fill='black')
            d.text((x0 + 26, y0 + gh - 78), f"对话示例 · P{idx}", font=font(40), fill='#333')

    d.text((w // 2 - 90, 24), f"第 {idx} / {total} 页", font=font(46), fill='black')
    d.text((w // 2 - 90, h - 84), f"— 第 {idx} 页 —", font=font(44), fill='black')
    return im


def build(path, total, w, h, rows=2, cols=2):
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as z:
        for i in range(1, total + 1):
            buf = io.BytesIO()
            four_koma(i, total, w, h, rows, cols).save(buf, 'JPEG', quality=88)
            z.writestr(f"{i:03d}.jpg", buf.getvalue())
    print("OK", path)


if __name__ == '__main__':
    out = sys.argv[1] if len(sys.argv) > 1 else '.'
    os.makedirs(out, exist_ok=True)
    # ① 两行四格，高宽比 1.5 —— 普通页漫区间（< 2.2）
    build(os.path.join(out, '测试漫画 两行四格12页.cbz'), 12, 1200, 1800)
    # ② 细长四格，高宽比 2.5 —— 适宽会纵向溢出（验证"不裁内容"）
    build(os.path.join(out, '测试漫画 细长四格8页.cbz'), 8, 1200, 3000, rows=4, cols=2)
