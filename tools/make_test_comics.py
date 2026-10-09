# -*- coding: utf-8 -*-
"""生成漫画阅读器的测试素材：
  - 普通漫画 CBZ（24 页，1200x1800）
  - 条漫 CBZ（8 页，800x5200 长图，测上下连续滚动）
  - 图片文件夹（10 页散图，测文件夹来源）
  - 一个 PDF（12 页，测 PdfRenderer 通道）
用法: python make_test_comics.py <输出目录>
"""
import os, sys, zipfile
from PIL import Image, ImageDraw, ImageFont

W, H = 1200, 1800


def font(size):
    for p in (r'C:\Windows\Fonts\msyh.ttc', r'C:\Windows\Fonts\simhei.ttf',
              r'C:\Windows\Fonts\arial.ttf'):
        if os.path.exists(p):
            try:
                return ImageFont.truetype(p, size)
            except Exception:
                pass
    return ImageFont.load_default()


def page(idx, total, w=W, h=H, strip=False):
    im = Image.new('RGB', (w, h), 'white')
    d = ImageDraw.Draw(im)
    # 外框
    d.rectangle([8, 8, w - 8, h - 8], outline='black', width=6)

    if strip:
        # 条漫：竖向多格
        bands = ['#FFE0E0', '#E0FFE0', '#E0E0FF', '#FFF3C4', '#F0E0FF']
        y = 40
        for k in range(5):
            bh = (h - 120) // 5
            d.rectangle([40, y, w - 40, y + bh - 20],
                        fill=bands[(idx + k) % len(bands)], outline='black', width=4)
            d.text((60, y + 20), f"P{idx + 1} 格{k + 1}", font=font(48), fill='black')
            y += bh
        d.text((w // 2 - 120, h - 90), f"{idx + 1} / {total}", font=font(56), fill='black')
        return im

    # 普通页：页眉 + 两格 + 页脚
    d.text((40, 30), f"TEST COMIC  -  page {idx + 1} of {total}", font=font(44), fill='black')
    d.line([20, 110, w - 20, 110], fill='black', width=4)

    colors = ['#FFD9D9', '#D9FFD9', '#D9D9FF', '#FFF0C9']
    d.rectangle([60, 160, w - 60, 900], fill=colors[idx % 4], outline='black', width=5)
    d.text((110, 220), f"PANEL 1", font=font(72), fill='black')
    d.text((110, 330), f"页码 {idx + 1}", font=font(120), fill=(180, 30, 30))

    d.rectangle([60, 950, w - 60, 1650], fill=colors[(idx + 2) % 4], outline='black', width=5)
    d.text((110, 1010), f"PANEL 2", font=font(72), fill='black')
    # 会变化的图形，便于确认翻页真的生效
    for k in range(idx % 7 + 1):
        cx = 200 + k * 120
        d.ellipse([cx, 1200, cx + 90, 1290], fill=(30, 30, 180))

    d.text((40, 1700), f"natural-order check: {idx + 1}", font=font(40), fill='#666666')
    # 页码色条（便于肉眼确认当前第几页）
    d.rectangle([0, h - 26, w, h], fill=(40 + idx * 8 % 200, 60, 160))
    return im


def build_cbz(path, pages, w=W, h=H, strip=False):
    with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as z:
        for i in range(pages):
            im = page(i, pages, w, h, strip)
            import io
            buf = io.BytesIO()
            im.save(buf, 'JPEG', quality=82)
            # 故意用 1.jpg 2.jpg ... 12.jpg，验证自然排序（字典序会把 10 排到 2 前面）
            z.writestr(f'{i + 1}.jpg', buf.getvalue())
    print(f'  {os.path.basename(path)}  {pages} 页  {os.path.getsize(path) / 1024:.0f} KB')


def build_folder(dirpath, pages):
    os.makedirs(dirpath, exist_ok=True)
    for i in range(pages):
        im = page(i, pages)
        im.save(os.path.join(dirpath, f'{i + 1:02d}.png'), 'PNG')
    print(f'  {os.path.basename(dirpath)}/  {pages} 页（散图文件夹）')


def build_pdf(path, pages):
    ims = [page(i, pages) for i in range(pages)]
    ims[0].save(path, save_all=True, append_images=ims[1:], resolution=150)
    print(f'  {os.path.basename(path)}  {pages} 页  {os.path.getsize(path) / 1024:.0f} KB')


if __name__ == '__main__':
    out = sys.argv[1] if len(sys.argv) > 1 else 'comics'
    os.makedirs(out, exist_ok=True)
    print('生成测试素材 ->', out)
    build_cbz(os.path.join(out, '测试漫画 普通24页.cbz'), 24)
    build_cbz(os.path.join(out, '测试漫画 条漫8页.cbz'), 8, w=800, h=5200, strip=True)
    build_folder(os.path.join(out, '测试漫画 文件夹10页'), 10)
    build_pdf(os.path.join(out, '测试漫画 12页.pdf'), 12)
    print('完成')
