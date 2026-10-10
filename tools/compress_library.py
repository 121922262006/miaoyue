# -*- coding: utf-8 -*-
"""把漫画**压缩**成 CBZ（默认重编码为 WebP）—— 给存储紧张的那台设备用。

## 为什么这么做
- 喵阅从皮皮喵导入时是**原样复制**页面（一份内容在手机上存了两遍：皮皮喵源 + 喵阅离线副本）；
- 手机上的页多是 `q75 JPEG`，**重编码成 WebP（q80）通常能再省 25~40%**；
- 打成 **CBZ**（zip 存储、不二次压缩）还能把"32 万个散文件"变成"几千个文件"，
  手机扫描/导入/翻页都更快（喵阅有自研 ZIP 中央目录读取，CBZ 是它的一等公民）。

## 它认得的输入形态
- **一个目录 = 一本书**：目录下是页图（`.jpg/.png/.webp/...`）；
- ★ 皮皮喵的下载：页文件**没有扩展名**，名字是 `0 1 2 3 …`，内容是 JPEG → 按**内容嗅探**，不看扩展名；
- 也可以是已经打好的 `.cbz / .zip`（会把里面的页重编码后再打包）。

## 安全约定
- **只读源**：绝不修改、绝不删除源文件；
- 输出先写临时文件，校验（条目数 + 抽查解码）通过后才原子改名；
- 已存在的输出默认跳过（可 `--force` 重做），中断后重跑不会从头再来。

用法：
  # 先看一眼能省多少（不写正式产物，只报体积）
  python tools/compress_library.py <源目录> <输出目录> --limit 20 --dry-run

  # 对比几个质量档，挑一个（对 --limit 本书各跑一遍，只报体积）
  python tools/compress_library.py <源目录> <输出目录> --limit 20 --qualities 90,80,70

  # 正式压（8 进程；跑完出报告 JSON）
  python tools/compress_library.py <源目录> <输出目录> --quality 80 --jobs 8

  # 只换容器不重编码（无损，省得少但零损失）
  python tools/compress_library.py <源目录> <输出目录> --format copy
"""
import argparse
import concurrent.futures as cf
import io
import json
import os
import re
import sys
import time
import zipfile

from PIL import Image

# 常见图片后缀（只用来"快速筛"，真正的判据是**内容嗅探**）
IMAGE_EXT = {'.jpg', '.jpeg', '.jfif', '.png', '.webp', '.bmp', '.gif', '.avif', '.heic', '.tif', '.tiff'}
ARCHIVE_EXT = {'.cbz', '.zip'}

MAGICS = (
    (b'\xff\xd8\xff', 'jpeg'),
    (b'\x89PNG\r\n\x1a\n', 'png'),
    (b'GIF87a', 'gif'),
    (b'GIF89a', 'gif'),
    (b'BM', 'bmp'),
)


def sniff(head: bytes):
    """按内容认图片格式（皮皮喵的页没有扩展名，只能这样认）。"""
    for magic, name in MAGICS:
        if head.startswith(magic):
            return name
    if head[:4] == b'RIFF' and head[8:12] == b'WEBP':
        return 'webp'
    if head[4:8] == b'ftyp':
        return 'heif'          # avif/heic 同族，交给 PIL 再判
    return None


def natural_key(name: str):
    """自然序：2 < 10（页码排序必须这样，否则第 10 页会排到第 2 页前面）。"""
    return [int(t) if t.isdigit() else t.lower() for t in re.split(r'(\d+)', name)]


def list_books(src: str):
    """源目录下每个子目录 = 一本书；也接受源目录里直接放的 cbz/zip。"""
    books = []
    for name in sorted(os.listdir(src), key=natural_key):
        p = os.path.join(src, name)
        if os.path.isdir(p):
            books.append((name, p))
        elif os.path.splitext(name)[1].lower() in ARCHIVE_EXT:
            books.append((os.path.splitext(name)[0], p))
    return books


def pages_of_dir(d: str):
    out = []
    for name in sorted(os.listdir(d), key=natural_key):
        p = os.path.join(d, name)
        if not os.path.isfile(p):
            continue
        ext = os.path.splitext(name)[1].lower()
        if ext and ext not in IMAGE_EXT:
            continue                      # 明确是别的类型（.txt/.db…）就跳过
        try:
            with open(p, 'rb') as f:
                head = f.read(16)
        except OSError:
            continue
        if sniff(head):
            out.append(p)
    return out


def read_pages(path: str):
    """→ [(名字, 原始字节)]；目录与 cbz/zip 都支持。"""
    if os.path.isdir(path):
        return [(os.path.basename(p), open(p, 'rb').read()) for p in pages_of_dir(path)]
    with zipfile.ZipFile(path) as z:
        names = [n for n in z.namelist() if not n.endswith('/')]
        names.sort(key=natural_key)
        out = []
        for n in names:
            data = z.read(n)
            if sniff(data[:16]):
                out.append((os.path.basename(n), data))
        return out


def encode_page(data: bytes, fmt: str, quality: int, max_width: int):
    """把一页重编码；返回 (新字节, 宽, 高, 说明)。

    ★ 三条"别毁数据/别无意义"的规矩：
    1. **动图（多帧 GIF/WebP）原样保留** —— 只取第一帧会把其余帧**静默丢掉**。
       实测踩过：某本 89 页是 360×480 的多帧 GIF，每页 4.8 MB，转码后"省 99.5%"，
       其实是把动画帧全删了。
    2. **转完更大就用原来的**（已经压得很狠的页再编码只会更长）。
    3. 关掉 alpha/调色板时统一走 RGB（顺带丢掉 EXIF）。
    """
    if fmt == 'copy':
        return data, 0, 0, 'copy'
    with Image.open(io.BytesIO(data)) as im:
        frames = getattr(im, 'n_frames', 1)
        if frames > 1:
            return data, im.size[0], im.size[1], 'animated-keep'
        im.load()
        w, h = im.size
        if max_width and w > max_width:
            nh = max(1, round(h * max_width / w))
            im = im.resize((max_width, nh), Image.LANCZOS)
            w, h = im.size
        if im.mode not in ('RGB', 'L'):
            im = im.convert('RGB')
        buf = io.BytesIO()
        if fmt == 'webp':
            im.save(buf, 'WEBP', quality=quality, method=4)
        elif fmt == 'jpeg':
            im.save(buf, 'JPEG', quality=quality, optimize=True, progressive=True)
        elif fmt == 'png':
            im.save(buf, 'PNG', optimize=True)
        else:
            raise ValueError('未知格式 ' + fmt)
        out = buf.getvalue()
        if len(out) >= len(data):
            return data, w, h, 'kept-original'      # 转完更大 → 退回原字节
        return out, w, h, 'encoded'


def psnr_of(a: bytes, b: bytes):
    """重编码前后画质的客观差（只在 --psnr 抽样时算）。"""
    try:
        import math
        import numpy as np
        with Image.open(io.BytesIO(a)) as x, Image.open(io.BytesIO(b)) as y:
            xa = np.asarray(x.convert('L'), dtype=np.float64)
            ya = np.asarray(y.convert('L').resize(x.size), dtype=np.float64)
        mse = float(((xa - ya) ** 2).mean())
        return 99.0 if mse <= 1e-9 else 10 * math.log10(255.0 ** 2 / mse)
    except Exception:
        return None


def process_book(job):
    """压一本书：→ 统计字典。任何异常都记在结果里，不影响别的书。"""
    title, src, out_dir, fmt, quality, max_width, force, psnr_n = job
    out_path = os.path.join(out_dir, title + '.cbz')
    t0 = time.time()
    res = {'title': title, 'src': src, 'out': out_path, 'ok': False, 'pages': 0,
           'src_bytes': 0, 'out_bytes': 0, 'skipped': False, 'skippedPages': 0,
           'psnr': [], 'error': None}
    try:
        if os.path.exists(out_path) and not force:
            res['ok'] = True
            res['skipped'] = True
            res['src_bytes'] = os.path.getsize(out_path)
            res['out_bytes'] = res['src_bytes']
            return res
        pages = read_pages(src)
        if not pages:
            res['error'] = '没有认出来的页'
            return res
        res['src_bytes'] = sum(len(d) for _, d in pages)
        tmp = out_path + '.part'
        os.makedirs(out_dir, exist_ok=True)
        with zipfile.ZipFile(tmp, 'w', zipfile.ZIP_STORED) as z:
            for i, (name, data) in enumerate(pages, 1):
                new, w, h, how = encode_page(data, fmt, quality, max_width)
                if how in ('animated-keep', 'kept-original'):
                    res['skippedPages'] += 1
                    ext = os.path.splitext(name)[1].lstrip('.').lower() or 'gif'
                else:
                    ext = {'webp': 'webp', 'jpeg': 'jpg', 'png': 'png'}.get(fmt, 'jpg')
                z.writestr('%05d.%s' % (i, ext), new)
                res['out_bytes'] += len(new)
                if psnr_n and i <= psnr_n and how == 'encoded':
                    v = psnr_of(data, new)
                    if v is not None:
                        res['psnr'].append(round(v, 2))
        # 校验：条目数对得上、抽查第一页能解码
        with zipfile.ZipFile(tmp) as z:
            names = [n for n in z.namelist() if not n.endswith('/')]
            if len(names) != len(pages):
                res['error'] = '条目数不符：%d != %d' % (len(names), len(pages))
                os.remove(tmp)
                return res
            with Image.open(io.BytesIO(z.read(names[0]))) as im:
                im.load()
        os.replace(tmp, out_path)          # 原子改名
        res['pages'] = len(pages)
        res['ok'] = True
    except Exception as e:                  # 单本失败不影响整批
        res['error'] = '%s: %s' % (type(e).__name__, e)
        for p in (out_path + '.part',):
            if os.path.exists(p):
                try:
                    os.remove(p)
                except OSError:
                    pass
    res['ms'] = int((time.time() - t0) * 1000)
    return res


def human(n):
    for unit in ('B', 'KB', 'MB', 'GB', 'TB'):
        if n < 1024 or unit == 'TB':
            return '%.1f %s' % (n, unit)
        n /= 1024.0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('src', help='源目录（每个子目录 = 一本书；也接受 cbz/zip）')
    ap.add_argument('out', help='输出目录（与源不同；产物是 <书名>.cbz）')
    ap.add_argument('--format', default='webp', choices=['webp', 'jpeg', 'png', 'copy'],
                    help='webp=最省（推荐）；copy=只换容器不重编码')
    ap.add_argument('--quality', type=int, default=80)
    ap.add_argument('--max-width', type=int, default=0, help='超过就缩到该宽度（0=不缩）')
    ap.add_argument('--jobs', type=int, default=max(1, (os.cpu_count() or 4) - 1))
    ap.add_argument('--limit', type=int, default=0, help='只处理前 N 本（先试跑用）')
    ap.add_argument('--force', action='store_true', help='已存在的产物重做')
    ap.add_argument('--dry-run', action='store_true', help='不写产物，只报体积')
    ap.add_argument('--qualities', default='', help='逗号分隔的质量档，各跑一遍只比体积')
    ap.add_argument('--psnr', type=int, default=0, help='每本抽样 N 页算 PSNR（看画质代价）')
    ap.add_argument('--report', default='', help='报告 JSON 路径（默认写到输出目录）')
    args = ap.parse_args()

    src = os.path.abspath(args.src)
    out = os.path.abspath(args.out)
    if not os.path.isdir(src):
        print('源目录不存在：%s' % src)
        return 1
    if os.path.commonpath([src, out]) == src and not args.dry_run:
        print('输出目录不能在源目录里面（怕你误以为源被改了）：%s' % out)
        return 1

    books = list_books(src)
    if args.limit:
        books = books[:args.limit]
    if not books:
        print('源目录里没找到书（子目录或 cbz/zip）')
        return 1
    print('共 %d 本书，格式=%s 质量=%s 限宽=%s 进程=%d%s'
          % (len(books), args.format, args.quality, args.max_width or '不限',
             args.jobs, '（试跑，不写产物）' if args.dry_run else ''))
    if args.dry_run:
        out = os.path.join(os.path.abspath(os.environ.get('TEMP', '/tmp')), 'compress_dryrun')
    os.makedirs(out, exist_ok=True)

    # 多质量档对比：只报体积，帮你挑档
    if args.qualities:
        for q in [int(x) for x in args.qualities.split(',') if x.strip()]:
            jobs = [(t, p, out, args.format, q, args.max_width, True, 0) for t, p in books]
            with cf.ProcessPoolExecutor(max_workers=args.jobs) as ex:
                rs = list(ex.map(process_book, jobs))
            before = sum(r['src_bytes'] for r in rs)
            after = sum(r['out_bytes'] for r in rs)
            print('  q%-3d → %s（源 %s，压缩率 %.1f%%）'
                  % (q, human(after), human(before), (1 - after / max(1, before)) * 100))
        return 0

    jobs = [(t, p, out, args.format, args.quality, args.max_width, args.force, args.psnr)
            for t, p in books]
    t0 = time.time()
    results = []
    with cf.ProcessPoolExecutor(max_workers=args.jobs) as ex:
        for i, r in enumerate(ex.map(process_book, jobs), 1):
            results.append(r)
            flag = 'ok ' if r['ok'] else 'FAIL'
            extra = '' if r['ok'] else ('  ' + str(r['error']))
            if not r['skipped']:
                ratio = (1 - r['out_bytes'] / max(1, r['src_bytes'])) * 100
                skip_note = ('  跳过 %d 页（动图/转完更大）' % r['skippedPages']) if r['skippedPages'] else ''
                print('[%4d/%d] %s %-40s %s → %s (%+.1f%%)%s%s'
                      % (i, len(jobs), flag, r['title'][:40], human(r['src_bytes']),
                         human(r['out_bytes']), -ratio, extra, skip_note))
            else:
                print('[%4d/%d] 跳过（已有产物） %s' % (i, len(jobs), r['title'][:40]))

    before = sum(r['src_bytes'] for r in results if not r['skipped'])
    after = sum(r['out_bytes'] for r in results if not r['skipped'])
    ok = [r for r in results if r['ok'] and not r['skipped']]
    bad = [r for r in results if not r['ok']]
    print('\n== 汇总 ==')
    print('  成功 %d 本 / 失败 %d 本 / 跳过 %d 本；用时 %d s'
          % (len(ok), len(bad), len(results) - len(ok) - len(bad), time.time() - t0))
    if before:
        print('  源 %s → 产物 %s，**省 %.1f%%**' % (human(before), human(after), (1 - after / before) * 100))
    skip_pages = sum(r['skippedPages'] for r in results)
    if skip_pages:
        print('  跳过 %d 页（动图原样保留 / 转完更大就退回原字节）' % skip_pages)
    psnrs = [v for r in ok for v in r['psnr']]
    if psnrs:
        print('  抽样 PSNR：最低 %.2f / 平均 %.2f dB（>40 基本看不出差别）'
              % (min(psnrs), sum(psnrs) / len(psnrs)))
    for r in bad[:10]:
        print('  失败：%s — %s' % (r['title'], r['error']))
    biggest = sorted(ok, key=lambda r: r['src_bytes'] - r['out_bytes'], reverse=True)[:5]
    if biggest:
        print('  省得最多的 5 本：')
        for r in biggest:
            print('    %-40s %s → %s' % (r['title'][:40], human(r['src_bytes']), human(r['out_bytes'])))

    report = args.report or os.path.join(out, 'compress-report.json')
    with open(report, 'w', encoding='utf-8') as f:
        json.dump({'format': args.format, 'quality': args.quality, 'maxWidth': args.max_width,
                   'srcBytes': before, 'outBytes': after, 'books': results}, f,
                  ensure_ascii=False, indent=1)
    print('  报告：%s' % report)
    print('  产物目录：%s（用喵阅「导入漫画文件」选它，或整批拷到手机）' % out)
    return 0


if __name__ == '__main__':
    sys.exit(main())
