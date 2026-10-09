"""生成大图漫画用于内存压测（tools 用，不属于 App）。

用法: python make_big_comic.py <输出.cbz> [页数] [宽] [高] [质量]
"""
import io
import os
import sys
import zipfile

from PIL import Image, ImageDraw

out = sys.argv[1]
pages = int(sys.argv[2]) if len(sys.argv) > 2 else 8
w = int(sys.argv[3]) if len(sys.argv) > 3 else 4000
h = int(sys.argv[4]) if len(sys.argv) > 4 else 6000
quality = int(sys.argv[5]) if len(sys.argv) > 5 else 70

with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED) as z:
    for i in range(1, pages + 1):
        # 画点有细节的东西：渐变 + 方块 + 文字，保证 JPEG 体积贴近真实扫描件
        im = Image.new("RGB", (w, h))
        dr = ImageDraw.Draw(im)
        for y in range(0, h, 64):
            shade = (y * 255) // max(1, h)
            dr.rectangle([0, y, w, y + 63], fill=(shade, 255 - shade, (shade * 7) % 255))
        for k in range(0, 60):
            x = (k * 977) % max(1, w - 400)
            yy = (k * 613) % max(1, h - 400)
            dr.rectangle([x, yy, x + 380, yy + 380], outline=(0, 0, 0), width=6)
        dr.rectangle([40, 40, w - 40, 240], fill=(255, 255, 255))
        dr.text((80, 100), f"STRESS PAGE {i}  {w}x{h}", fill=(0, 0, 0))
        buf = io.BytesIO()
        im.save(buf, "JPEG", quality=quality)
        z.writestr(f"{i:05d}.jpg", buf.getvalue())
        print(f"  page {i}: {buf.tell()/1024/1024:.2f} MB")

print("cbz:", out, f"{os.path.getsize(out)/1024/1024:.1f} MB", f"{pages} 页 {w}x{h}")
