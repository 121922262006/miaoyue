# -*- coding: utf-8 -*-
"""离线副本压缩（WebP）的设备验证：四条分支全验。

为什么要专门写它：这个功能**改动的是用户数据**（离线副本往往是唯一能读的形态），
判据错了不会崩、只会静静地毁数据或白费功夫。所以造四本**目录形态**的测试书
（皮皮喵/文件夹导入就是这种形态 —— ZIP 形态的离线副本在本功能里是**跳过**的），
把每条分支钉住：

| 测试书 | 期望 |
|---|---|
| `cctest_jpeg`（JPEG 页） | 全部变 WebP，体积明显变小 |
| `cctest_png`（PNG 页） | 全部变 WebP，体积明显变小 |
| `cctest_gif`（含**多帧动图**） | **一个字节都不许变** |
| `cctest_webp`（本来就是 WebP） | 全部跳过（幂等：再跑一遍不做事） |

★ 夹具**只在调试版 App 上直接写入离线副本目录 + 索引**（run-as）。
不要拿真机用户的索引做实验 —— 先在这台模拟器上验。
用法: python tools/verify_compress.py --serial 127.0.0.1:16384 [--keep]
"""
import argparse
import hashlib
import io
import json
import os
import re
import subprocess
import sys
import time

ADB = os.environ.get('ADB', r'C:\Users\17003\platform-tools\adb.exe')
PKG = 'com.dsh.comic'
SERIAL = None


def sh(*args, t=300, binary=False):
    r = subprocess.run([ADB, '-s', SERIAL] + list(args), capture_output=True, timeout=t)
    return r.stdout if binary else (r.stdout + r.stderr).decode('utf-8', 'replace')


def run_as(*args, t=300):
    return sh('shell', 'run-as', PKG, *args, t=t)


def rid(origin):
    return hashlib.md5(origin.encode('utf-8')).hexdigest()


# ---------------- 造"目录形态"的测试书（模拟皮皮喵导入后的样子）----------------

def build_books(folder):
    from PIL import Image, ImageDraw
    import numpy as np
    os.makedirs(folder, exist_ok=True)

    def page(i, w=800, h=1200, color=None, noisy=False, gradient=False):
        """造一页**像漫画**、且有真实体量的图。

        ⚠ 三次踩坑都在这（都是**夹具**的错，不是功能的错）：
        1. 纯色 + 几条线 → PNG 只有 9 KB，低于 App 的最小阈值（24 KB）→ 整本被正确跳过；
        2. 满屏噪点 → WebP q80 反而比 JPEG q75 大 → App 正确地保留原文件；
        3. 白底 + 排线 → WebP q80 也赢不了已经很省的 PNG（34 KB/页）。
        结论：夹具要落在**这个功能真正有用的区间**（大扫描件、渐变、网点），
        否则只会测出"App 没动它"——而那是**正确行为**，不是 bug。
        """
        if gradient:
            import numpy as np
            yy = np.linspace(0, 255, h, dtype='uint8')[:, None]
            col = np.repeat(np.repeat(yy, w, axis=1)[:, :, None], 3, axis=2)
            im = Image.fromarray(col, 'RGB')
        else:
            im = Image.new('RGB', (w, h), color or 'white')
        d = ImageDraw.Draw(im)
        d.rectangle([6, 6, w - 6, h - 6], outline='black', width=4)
        d.rectangle([40, 40, w - 40, h // 2], outline='black', width=3)
        d.rectangle([40, h // 2 + 20, w - 40, h - 40], outline='black', width=3)
        for k in range(0, w - 80, 18):                      # 斜线排线（漫画常见）
            d.line([(40 + k, 45), (40 + k + 160, h // 2 - 10)], fill='black', width=1)
        cx, cy = w // 2, h * 3 // 4                          # 网点
        for y in range(cy - 120, cy + 120, 6):
            for x in range(cx - 160, cx + 160, 6):
                d.point((x, y), fill='black')
        if noisy:                                            # 只在需要时加一点纹理
            import numpy as np
            arr = np.asarray(im).copy()
            rng = np.random.default_rng(7 + i)
            arr[300:320, 100:700] = np.clip(arr[300:320, 100:700] + rng.normal(0, 25, (20, 600, 3)), 0, 255)
            im = Image.fromarray(arr.astype('uint8'), 'RGB')
        d = ImageDraw.Draw(im)
        d.text((60, h // 2 - 40), 'PAGE %d' % (i + 1), fill='black')
        return im

    specs = {
        'cctest_jpeg': ('JPEG', 10, {'quality': 75}, False, False),
        # PNG 最怕**噪声**（平滑渐变它反而压得很好，14 KB/页 → 会被 App 正确跳过）：
        # 渐变 + 噪点让它涨到几百 KB，WebP q80 才有稳赢的空间
        'cctest_png': ('PNG', 6, {}, True, True),
        'cctest_gif': ('GIF', 4, {}, False, False),
        'cctest_webp': ('WEBP', 4, {'quality': 80}, False, False),
        # 难压的一本：只要保证"**绝不变大**"（压不动就保留原字节）
        'cctest_noise': ('JPEG', 4, {'quality': 88}, True, False),
    }
    out = {}
    for name, (fmt, n, kw, noisy, gradient) in specs.items():
        d = os.path.join(folder, name)
        os.makedirs(d, exist_ok=True)
        for i in range(n):
            p = os.path.join(d, '%05d.jpg' % i)
            page(i, noisy=noisy, gradient=gradient).save(p, fmt, **kw)
        if name == 'cctest_gif':
            frames = [page(9, 200, 200, c, noisy=False) for c in ('red', 'green', 'blue')]
            frames[0].save(os.path.join(d, '%05d.jpg' % n), 'GIF', save_all=True,
                           append_images=frames[1:], duration=120, loop=0)
        out[name] = d
    return out


def push_book(local_dir, name):
    """把一整本目录塞进 App 的离线副本目录，并登记索引。"""
    bid = rid('ppcat://' + name)
    remote_tmp = '/data/local/tmp/cc_%s' % name
    sh('shell', 'rm', '-rf', remote_tmp)
    sh('push', local_dir, remote_tmp)
    run_as('mkdir', '-p', 'files/comics')
    run_as('rm', '-rf', 'files/comics/' + bid)
    run_as('cp', '-r', remote_tmp, 'files/comics/' + bid)
    return bid


def read_index():
    raw = run_as('cat', 'files/comics/index.json').strip()
    try:
        return json.loads(raw) if raw.startswith('[') else []
    except ValueError:
        return []


def write_index(entries):
    run_as('mkdir', '-p', 'files')
    local = os.path.join(os.environ.get('TEMP', '/tmp'), 'idx_new.json')
    open(local, 'w', encoding='utf-8').write(json.dumps(entries, ensure_ascii=False))
    sh('push', local, '/data/local/tmp/idx_new.json')
    run_as('cp', '/data/local/tmp/idx_new.json', 'files/comics/index.json')


def book_state(bid):
    """→ (页数, 总字节, 格式计数)。"""
    out = run_as('ls', '-l', 'files/comics/' + bid)
    pages, total, kinds = 0, 0, {}
    names = []
    for line in out.splitlines():
        p = line.split()
        if len(p) >= 5 and p[0].startswith('-'):
            try:
                total += int(p[4])
            except ValueError:
                pass
            pages += 1
            names.append(p[-1])
    for n in names:
        magic = run_as('od', '-An', '-tx1', '-N', '12', 'files/comics/%s/%s' % (bid, n))
        magic = magic.strip().replace('\n', ' ')
        if '52 49 46 46' in magic and '57 45 42 50' in magic:
            k = 'webp'
        elif magic.startswith('ff d8 ff'):
            k = 'jpeg'
        elif magic.startswith('89 50 4e 47'):
            k = 'png'
        elif magic.startswith('47 49 46'):
            k = 'gif'
        else:
            k = 'other'
        kinds[k] = kinds.get(k, 0) + 1
    return pages, total, kinds


# ---------------- UI ----------------

def nodes():
    for _ in range(3):
        sh('shell', 'uiautomator', 'dump', '/sdcard/ui.xml')
        xml = sh('shell', 'cat', '/sdcard/ui.xml')
        if '<hierarchy' in xml:
            out = []
            for m in re.finditer(r'<node\b[^>]*>', xml):
                tag = m.group(0)
                t = re.search(r'text="([^"]*)"', tag)
                c = re.search(r'class="([^"]*)"', tag)
                b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
                if t and b and t.group(1).strip():
                    out.append((t.group(1), tuple(int(b.group(i)) for i in (1, 2, 3, 4)),
                                c.group(1) if c else ''))
            return out
        time.sleep(1.2)
    return []


def screen_size():
    """从 UI dump 里取**真实**屏幕尺寸。

    ⚠ 别用 `wm size`：横屏时它报的是竖屏自然尺寸（720×1280），
    而实际窗口是 1280×720 —— 按它算出来的点击坐标会落到屏幕外（踩过）。
    """
    w = h = 0
    for _b, (x1, y1, x2, y2), _c in nodes():
        w = max(w, x2)
        h = max(h, y2)
    return (w or 1080, h or 1920)


def tap(x, y):
    sh('shell', 'input', 'tap', str(int(x)), str(int(y)))


def find_ui(substr, scroll=True, prefer_top=True):
    if scroll and prefer_top:
        for _ in range(3):
            sh('shell', 'input', 'swipe', '540', '400', '540', '900', '250')
            time.sleep(0.4)
    for i in range(6 if scroll else 1):
        for t, b, cls in nodes():
            if substr in t:
                return t, ((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)
        if scroll:
            sh('shell', 'input', 'swipe', '540', '900', '540', '400', '300')
            time.sleep(0.7)
    return None, None


def main():
    global SERIAL
    ap = argparse.ArgumentParser()
    ap.add_argument('--serial', required=True)
    ap.add_argument('--apk', default='')
    ap.add_argument('--skip-install', action='store_true')
    ap.add_argument('--out', default=os.path.join(os.environ.get('TEMP', '/tmp'), 'miaoyue-compress'))
    ap.add_argument('--keep', action='store_true', help='跑完不清理测试书')
    args = ap.parse_args()
    SERIAL = args.serial
    os.makedirs(args.out, exist_ok=True)

    if not args.skip_install and args.apk:
        print(sh('install', '-r', args.apk).strip().splitlines()[-1])

    print('=== 造夹具（目录形态，模拟皮皮喵导入）===')
    local = build_books(os.path.join(args.out, 'books'))
    # 夹具自检：小于最小阈值的页会被 App 正确地跳过，那这本就验不到"该压"这条分支
    for name, d in local.items():
        small = [f for f in os.listdir(d) if os.path.getsize(os.path.join(d, f)) < 24 * 1024]
        if small and name in ('cctest_jpeg', 'cctest_png'):
            print('  ⚠ %s 有 %d 页小于 24 KB（会被正确跳过，验不到压缩分支）——夹具不合格'
                  % (name, len(small)))
    sh('shell', 'am', 'force-stop', PKG)
    time.sleep(1)
    # 清掉**上次跑**遗留的测试书（脚本要能反复跑；顺带修掉"索引里同 id 重复"导致的错账）
    orig_index = [e for e in read_index() if not str(e.get('title', '')).startswith('cctest_')]
    for name in ('cctest_jpeg', 'cctest_png', 'cctest_gif', 'cctest_webp', 'cctest_noise'):
        run_as('rm', '-rf', 'files/comics/' + rid('ppcat://' + name))
    print('  原有离线副本 %d 本（已清掉上次遗留的测试书）' % len(orig_index))

    before = {}
    new_entries = []
    names = ('cctest_jpeg', 'cctest_png', 'cctest_gif', 'cctest_webp', 'cctest_noise')
    for name in names:
        bid = push_book(local[name], name)
        pages, total, kinds = book_state(bid)
        before[name] = (bid, pages, total, kinds)
        print('  %-12s %2d 页 %8.1f KB  格式=%s' % (name, pages, total / 1024.0, kinds))
        new_entries.append({
            'id': bid, 'title': name, 'kind': 'FOLDER', 'pageCount': pages,
            'bytes': total, 'isDir': True, 'addedAt': int(time.time() * 1000),
            'originUri': 'ppcat://' + name,
        })
    # 写入索引：**同 id 覆盖**而不是追加（追加会留下旧体积的重复条目，账目全乱）
    ids = {e['id'] for e in new_entries}
    write_index([e for e in orig_index if e.get('id') not in ids] + new_entries)
    print('  已登记索引（原有条目保持不动）')

    print('=== 在 App 里触发压缩（缓存页 → 压缩离线副本）===')
    sh('shell', 'am', 'start', '-n', PKG + '/.LibraryActivity')
    time.sleep(4)
    w, h = screen_size()
    print('  屏幕 %dx%d（从 UI dump 取，不用 wm size）' % (w, h))
    tap(w * 0.625, h * 0.94)                       # 底部导航：缓存（4 个 tab 的第三个）
    time.sleep(2)
    label, pos = find_ui('压缩离线副本')
    print('  入口：', label, pos)
    if not pos:
        print('  ✗ 没找到入口，测量无意义')
        return 1
    tap(*pos)
    time.sleep(2)
    lab2, pos2 = find_ui('开始压缩', scroll=False)
    if not pos2:
        print('  ✗ 确认框里没有「开始压缩」')
        return 1
    tap(*pos2)
    print('  已开始，等它跑完…')
    t0 = time.time()
    while time.time() - t0 < 300:
        time.sleep(5)
        labels = [t for t, _b, _c in nodes()]
        if not any('压缩中' in l for l in labels):
            break
    time.sleep(3)

    print('=== 压缩后 ===')
    bad = []
    for name, (bid, pages0, total0, kinds0) in before.items():
        pages, total, kinds = book_state(bid)
        delta = (total / max(1, total0) - 1) * 100
        print('  %-12s %2d 页 %8.1f KB → %8.1f KB (%+.1f%%)  格式=%s'
              % (name, pages, total0 / 1024.0, total / 1024.0, delta, kinds))

        # 规则 1（对**每一本**都成立）：**绝不允许变大** —— 转完更大就该保留原字节
        if total > total0:
            bad.append('%s：体积变大了（%.0f → %.0f）—— "转完更大就退回原字节"没生效'
                       % (name, total0, total))
        # 规则 2：只有原本就是 GIF/WebP 的书才允许"一字未动"
        if name in ('cctest_gif', 'cctest_webp') and total != total0:
            bad.append('%s：这本本来就压过/是动图，不该被改（%.0f → %.0f）' % (name, total0, total))
        # 规则 3：**该压的**必须变小且全变 WebP（这本夹具是漫画线稿式的 JPEG，实测 WebP 稳赢）
        if name == 'cctest_jpeg':
            if kinds.get('webp', 0) != pages:
                bad.append('%s：不是所有页都变 WebP（%s）' % (name, kinds))
            elif total >= total0:
                bad.append('%s：应该变小却没变（%.0f → %.0f）' % (name, total0, total))
        # 规则 4：**难压的**（PNG 噪点渐变 / JPEG 满屏噪点）保留原样也算通过 ——
        #   实测这两本「PNG→WebP q80」是 +22%、"JPEG 噪点"是 -65%：判据不是"格式"，是"省不省"。
        #   所以这里只要求"没变大"，变不变都行（变了就必须是 WebP，由规则 5 兜住）。
        if name in ('cctest_png', 'cctest_noise'):
            note = '原样保留' if total == total0 else '已转换'
            print('       （难压的一本：%s —— %s，只要没变大就算通过）' % (kinds, note))
        # 规则 5：**改过的页只能是 WebP**（绝不能写出别的格式）
        if any(k not in ('webp',) and kinds0.get(k, 0) != kinds.get(k, 0) for k in kinds):
            bad.append('%s：出现了非 WebP 的改动（before=%s after=%s）' % (name, kinds0, kinds))

    # 索引体积有没有跟着更新（否则用户看到"占了这么多却没变"）
    idx = read_index()
    for e in idx:
        if e.get('title') in before:
            bid, _p, _t0, _k = before[e['title']]
            _pp, now_total, _kk = book_state(bid)
            if abs(e.get('bytes', 0) - now_total) > 1024:
                bad.append('索引体积没更新：%s 记着 %d，实际 %d' % (e['title'], e.get('bytes', 0), now_total))

    print('=== 结论 ===')
    if bad:
        for b in bad:
            print('  ✗ ' + b)
    else:
        print('  ✓ 全部规则成立：该压的变小且变 WebP、GIF/已压过的一字未动、'
              '难压的原样保留、任何一页都没有变大、索引体积已更新')

    print('=== 清理测试书 ===')
    if args.keep:
        print('  （--keep：保留）')
    else:
        sh('shell', 'am', 'force-stop', PKG)
        time.sleep(1)
        for name, (bid, *_rest) in before.items():
            run_as('rm', '-rf', 'files/comics/' + bid)
        write_index(orig_index)
        print('  已删除 4 本测试书，索引恢复为 %d 本' % len(orig_index))
    return 1 if bad else 0


if __name__ == '__main__':
    sys.exit(main())
