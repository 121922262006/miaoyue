# -*- coding: utf-8 -*-
"""把 tools/real_samples/ 里的真实扫描页打包成 cbz，用于验证气泡合并阈值。

用法: python pack_real.py [输出路径] [页数]
"""
import io
import os
import sys
import zipfile

from PIL import Image

SRC = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'real_samples')


def main(out='real3.cbz', n=3):
    n = int(n)
    files = sorted(f for f in os.listdir(SRC) if f.lower().endswith(('.jpg', '.jpeg', '.png', '.webp')))
    if not files:
        raise SystemExit('real_samples 是空的')
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        for i, f in enumerate(files[:n]):
            im = Image.open(os.path.join(SRC, f)).convert('RGB')
            print('%s -> %dx%d' % (f, im.width, im.height))
            b = io.BytesIO()
            im.save(b, 'JPEG', quality=92)
            z.writestr('%03d.jpg' % i, b.getvalue())
    print('wrote', out, '(%d pages)' % min(n, len(files)))


if __name__ == '__main__':
    main(*(sys.argv[1:]))
