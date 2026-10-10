# -*- coding: utf-8 -*-
"""在一台设备上一键验证 AI 超分（GPU / Anime4K M·S 档 + 回落）。

为什么要有它：GPU 超分最容易出问题的地方是**机型**（GLES 驱动、能不能渲染 RGBA16F、
显存够不够），换一台机器就要重跑一遍"装包 → 开超分 → 打开低清页 → 看日志 → 截图对比"。
把这个流程脚本化，多台设备就变成一条命令一台。

它做这些事：
1. 打印设备画像（型号 / API / GPU / 堆上限 / 预算）；
2. 装 APK + 补权限 + 生成两张测试漫画并放进 **App 私有目录**（400×600 = M 档装得下；
   560×2000 = M 档装不下，应自动退 S。放私有目录是为了不依赖存储权限）；
3. 注入偏好（GPU 档 + 适宽），**注入不生效时自动改用 UI 点击**（华为实测注入会被忽略）；
4. 用 intent 直接打开漫画（不依赖书架顺序），抓日志判档位、截图；
5. （可选 `--baseline`）关掉超分再跑一次，两张截图算边缘能量与灰度相关；
6. （可选 `--check-warmup`）换档重启，用 `anime4k-gl` 线程名验证"没选 GPU 档就不建 EGL 上下文"；
7. 跑完**把真机上的偏好还原**（真机是用户自己在用的）。

用法：
  python tools/verify_superres.py --serial 127.0.0.1:16384
  python tools/verify_superres.py --serial <真机序列号> --apk app/build/outputs/apk/debug/app-debug.apk
  python tools/verify_superres.py --serial <真机序列号> --skip-install --baseline --check-warmup

退出码：0 = 跑完（结论看输出）；1 = 中途出错。
"""
import argparse
import os
import re
import subprocess
import sys
import tempfile
import time

ADB = os.environ.get('ADB', r'C:\Users\17003\platform-tools\adb.exe')
PKG = 'com.dsh.comic'
PREFS = 'shared_prefs/comic_reader.xml'
OUTDIR = os.path.join(tempfile.gettempdir(), 'miaoyue-superres')
OUT = None      # 实际输出目录（main 里按 --out 设）


def sh(*args, timeout=120, binary=False):
    """跑一条 adb 命令（列表参数，避免中文/空格被拷坏）。"""
    r = subprocess.run([ADB, '-s', SERIAL] + list(args), capture_output=True, timeout=timeout)
    if binary:
        return r.stdout
    return (r.stdout + r.stderr).decode('utf-8', 'replace')


def sh_rc(*args, timeout=300):
    r = subprocess.run([ADB, '-s', SERIAL] + list(args), capture_output=True, timeout=timeout)
    return r.returncode, (r.stdout + r.stderr).decode('utf-8', 'replace')


def shot(path):
    data = sh('exec-out', 'screencap', '-p', binary=True)
    if data[:4] == b'\x89PNG':
        open(path, 'wb').write(data)
        return len(data)
    return 0


def nodes():
    """uiautomator 语义树 → [(label, (x1,y1,x2,y2))]，只取有文字/描述的节点。"""
    for _ in range(3):
        sh('shell', 'rm -f /sdcard/ui.xml')
        sh('shell', 'uiautomator dump /sdcard/ui.xml')
        xml = sh('shell', 'cat /sdcard/ui.xml')
        if '<hierarchy' in xml:
            out = []
            for m in re.finditer(r'<node\b[^>]*>', xml):
                tag = m.group(0)
                d = re.search(r'content-desc="([^"]*)"', tag)
                t = re.search(r'text="([^"]*)"', tag)
                b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
                c = re.search(r'class="([^"]*)"', tag)
                lab = (d.group(1) if d and d.group(1).strip() else (t.group(1) if t else '')).strip()
                if lab and b:
                    out.append((lab, tuple(int(b.group(i)) for i in (1, 2, 3, 4)),
                                c.group(1) if c else ''))
            return out
        time.sleep(1.2)
    return []


def tap(x, y):
    sh('shell', 'input', 'tap', str(int(x)), str(int(y)))


def tap_label(sub, scroll_up=True, tries=6, exact=False):
    """按文字点一个节点；找不到就滚动着找（阅读设置面板比屏幕长）。

    ★ 两个都踩过的坑：
    1. 优先 **label 完全相同**、其次 **Button** —— 否则对话框正文「要把这本收进喵阅 吗？」
       会把 `收进喵阅` 抢走，连点 8 次正文，现象看起来像"intent 打不开漫画"；
    2. 导入完成后标题会变成「**已**收进喵阅」，仍然包含 `收进喵阅` →
       这时要用 `exact=True` 才点得到真按钮（`开始阅读` / `完成`）。
    """
    for i in range(tries):
        cands = [(lab, b, cls) for lab, b, cls in nodes()
                 if (lab.strip() == sub if exact else sub in lab)]
        if cands:
            cands.sort(key=lambda t: (t[0].strip() != sub, 'Button' not in t[2]))
            lab, (x1, y1, x2, y2), _ = cands[0]
            tap((x1 + x2) / 2, (y1 + y2) / 2)
            print('    点击 %r' % lab[:24])
            return True
        if i == tries - 1:
            break
        h = sh('shell', 'wm size').strip()
        m = re.search(r'(\d+)x(\d+)', h)
        w, hh = (int(m.group(1)), int(m.group(2))) if m else (1080, 1920)
        y_from, y_to = (int(hh * 0.85), int(hh * 0.35)) if scroll_up else (int(hh * 0.35), int(hh * 0.85))
        sh('shell', 'input', 'swipe', str(w // 2), str(y_from), str(w // 2), str(y_to), '300')
        time.sleep(0.8)
    return False


def set_pref(key, value, typ='int'):
    """改一个 SharedPreferences 值：拉出来 → 本地改 → 推回去 → run-as 覆盖。"""
    local = os.path.join(OUT or OUTDIR, 'prefs.xml')
    data = sh('shell', 'run-as', PKG, 'cat', PREFS)
    if '<map' not in data:
        return False
    tag = typ
    new = '<%s name="%s" value="%s" />' % (tag, key, value)
    pat = re.compile(r'<%s name="%s"(?:\s[^>]*)?(?:/>|>.*?</%s>)' % (tag, re.escape(key), tag), re.S)
    if pat.search(data):
        data = pat.sub('', data)          # 全部删掉再插一条（否则会留下重复键）
    data = data.replace('</map>', '    ' + new + '\n</map>')
    open(local, 'w', encoding='utf-8').write(data)
    sh('push', local, '/data/local/tmp/prefs.xml')
    sh('shell', 'run-as', PKG, 'cp', '/data/local/tmp/prefs.xml', PREFS)
    back = sh('shell', 'run-as', PKG, 'cat', PREFS)
    return ('name="%s" value="%s"' % (key, value)) in back


def clear_log():
    sh('shell', 'logcat', '-c')


def logs(tags=('SuperRes:*', 'Anime4k:*')):
    """抓日志（带时间戳，后面要算每一轮的耗时）。"""
    args = ['shell', 'logcat', '-d', '-v', 'time']
    for t in tags:
        args += ['-s', t]
    return sh(*args)


_TS = re.compile(r'(\d{2}):(\d{2}):(\d{2})\.(\d{3})')


def _ms(line):
    m = _TS.search(line or '')
    if not m:
        return None
    h, mi, s, ms = (int(x) for x in m.groups())
    return ((h * 60 + mi) * 60 + s) * 1000 + ms


def timings(keep):
    """从日志里算每一轮"档位 → GPU 超分"的耗时（多机对比时最关心这个）。"""
    out = []
    start = None
    for line in keep:
        t = _ms(line)
        if t is None:
            continue
        if '档位' in line:
            start = t
        elif 'GPU 超分' in line and start is not None:
            out.append(t - start)
            start = None
    return out


def generate_comics(folder):
    """生成两张测试漫画：小页（M 装得下）与条漫页（M 装不下 → 应退 S）。"""
    from PIL import Image, ImageDraw, ImageFont
    import zipfile

    def font(size):
        for p in (r'C:\Windows\Fonts\msyh.ttc', r'C:\Windows\Fonts\simhei.ttf'):
            if os.path.exists(p):
                try:
                    return ImageFont.truetype(p, size)
                except Exception:
                    pass
        return ImageFont.load_default()

    def page(idx, w, h):
        im = Image.new('RGB', (w, h), 'white')
        d = ImageDraw.Draw(im)
        d.rectangle([4, 4, w - 5, h - 5], outline='black', width=max(2, w // 100))
        m = w // 12
        d.rectangle([m, m, w - m, h // 2 - m], outline='black', width=max(2, w // 150))
        d.rectangle([m, h // 2 + m // 2, w - m, h - m], outline='black', width=max(2, w // 150))
        for k in range(0, w, max(4, w // 40)):
            d.line([(m + k // 2, m), (m + k, h // 2 - m)], fill='black', width=1)
        r = w // 8
        cx, cy = w // 2, h * 3 // 4
        d.ellipse([cx - r, cy - r, cx + r, cy + r], outline='black', width=max(2, w // 150))
        for y in range(cy - r, cy + r, 6):
            for x in range(cx - r, cx + r, 6):
                d.point((x, y), fill='black')
        d.text((m, h // 2 - m - w // 12), 'P%d' % (idx + 1), font=font(max(18, w // 8)), fill='black')
        return im

    def build(path, w, h, pages):
        with zipfile.ZipFile(path, 'w', zipfile.ZIP_DEFLATED) as z:
            for i in range(pages):
                t = path + '.%d.png' % i
                page(i, w, h).save(t)
                z.write(t, '%03d.png' % (i + 1))
                os.remove(t)
        return path

    os.makedirs(folder, exist_ok=True)
    return (build(os.path.join(folder, 'srtest_small_400x600.cbz'), 400, 600, 4),
            build(os.path.join(folder, 'srtest_strip_560x2000.cbz'), 560, 2000, 2))


def stage_comic(local, name):
    """把漫画放进 **App 私有目录**并返回 file:// URI。

    为什么不推 /sdcard：`file://` 读公共目录要先有存储权限，而 MANAGE_EXTERNAL_STORAGE
    得靠 `appops`（部分模拟器/ROM 上没有这个命令）。私有目录**不需要任何权限**，
    多机验证才不会被权限问题卡住（实测第一版就卡在这：导入报"没有读取权限"）。
    """
    remote_name = 'srtest_%s.cbz' % name
    sh('push', local, '/data/local/tmp/' + remote_name)
    sh('shell', 'run-as', PKG, 'mkdir', '-p', 'files/srtest')
    sh('shell', 'run-as', PKG, 'cp', '/data/local/tmp/' + remote_name, 'files/srtest/' + remote_name)
    return 'file:///data/data/%s/files/srtest/%s' % (PKG, remote_name)


def reader_open():
    """阅读器在前台吗。

    ⚠ 不能只找 `topResumedActivity`：华为 EMUI 的 dumpsys 里没有这个名字（只有 `mResumedActivity`），
    第一版因此把"其实已经打开了"误报成"打不开" —— 用 `mCurrentFocus` 两边都稳。
    """
    focus = sh('shell', 'dumpsys window | grep -m1 mCurrentFocus')
    return 'ReaderActivity' in focus


def open_comic(uri):
    """用 intent 打开：收进喵阅 → 开始阅读 → 阅读器（比翻书架可靠，且不依赖书架顺序）。"""
    sh('shell', 'am', 'force-stop', PKG)
    sh('shell', 'am', 'start', '-a', 'android.intent.action.VIEW',
       '-d', uri, '-t', 'application/zip', '-n', PKG + '/.OpenFileActivity')
    for _ in range(8):
        time.sleep(2)
        if reader_open():
            time.sleep(4)          # 让阅读器把页解码出来再触发增强
            return True
        # 顺序要紧：导入完成后标题是「已收进喵阅」（含 `收进喵阅`），所以先找真按钮
        if tap_label('开始阅读', tries=1, exact=True):
            continue
        if tap_label('收进喵阅', tries=1, exact=True):
            continue
        tap_label('完成', tries=1, exact=True)
    return reader_open()


def warmup_thread_present():
    """App 进程里有没有 `anime4k-gl` 这条 GL 线程（= 预热/探测是否发生过）。"""
    pid = sh('shell', 'pidof', PKG).strip()
    return bool(pid) and 'anime4k-gl' in sh('shell', 'ps', '-T', '-p', pid)


def check_warmup(saved_level):
    """验证「不选 GPU 档就不建 EGL 上下文」。

    为什么值得单独验：这一条是给**只当阅读器用的低端机**（4GB/Android 9 那类）省成本的 ——
    它们永远用不到 GPU 超分，凭什么启动时白建一个 EGL 上下文。
    靠线程名判断：`Anime4kGl` 这个 object 一被初始化就会起 `anime4k-gl` 线程。
    """
    print('=== 预热门控（换档看 anime4k-gl 线程）===')
    ok = True
    for level, expect in ((0, False), (3, True)):
        set_pref('reader_super_res', str(level))
        sh('shell', 'am', 'force-stop', PKG)
        time.sleep(1)
        sh('shell', 'am', 'start', '-n', PKG + '/.LibraryActivity')
        time.sleep(4)
        got = warmup_thread_present()
        ok = ok and (got == expect)
        print('  档位=%s → GL 线程 %s（期望 %s）%s'
              % (level, got, expect, '' if got == expect else '   ✗ 不符合预期'))
    set_pref('reader_super_res', str(saved_level if saved_level is not None else 0))
    return ok


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--serial', required=True)
    ap.add_argument('--apk', default=os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                                  '..', 'app', 'build', 'outputs', 'apk', 'debug', 'app-debug.apk'))
    ap.add_argument('--skip-install', action='store_true')
    ap.add_argument('--baseline', action='store_true', help='关掉超分再跑一次并对比截图')
    ap.add_argument('--check-warmup', action='store_true',
                    help='额外验证「不选 GPU 档就不建 EGL 上下文」（低端机省成本那条）')
    ap.add_argument('--out', default=OUTDIR)
    args = ap.parse_args()
    global SERIAL, OUT
    SERIAL = args.serial
    OUT = args.out
    os.makedirs(args.out, exist_ok=True)

    print('=== 设备画像 ===')
    print('  model   :', sh('shell', 'getprop ro.product.model').strip(),
          '/', sh('shell', 'getprop ro.product.brand').strip())
    print('  android :', sh('shell', 'getprop ro.build.version.release').strip(),
          '(API', sh('shell', 'getprop ro.build.version.sdk').strip() + ')')
    print('  heap    : growthlimit=', sh('shell', 'getprop dalvik.vm.heapgrowthlimit').strip(),
          ' heapsize=', sh('shell', 'getprop dalvik.vm.heapsize').strip())
    gles = sh('shell', 'dumpsys SurfaceFlinger | grep -m1 GLES').strip()
    print('  gpu     :', gles or '(取不到)')

    if not args.skip_install:
        print('=== 安装 ===')
        rc, out = sh_rc('install', '-r', os.path.abspath(args.apk))
        print('  ' + out.strip().splitlines()[-1])
        if 'Success' not in out:
            print('安装失败，退出'); return 1

    print('=== 权限 / 素材 ===')
    sh('shell', 'logcat', '-G', '8M')      # 华为的环形缓冲只有 256 KiB，日志几秒就被挤掉（实测）
    for perm in ('android.permission.READ_EXTERNAL_STORAGE', 'android.permission.WRITE_EXTERNAL_STORAGE'):
        sh('shell', 'pm', 'grant', PKG, perm)
    sh('shell', 'appops', 'set', PKG, 'MANAGE_EXTERNAL_STORAGE', 'allow')
    local_dir = os.path.join(args.out, 'comics')
    small, strip = generate_comics(local_dir)
    uri_small = stage_comic(small, 'small')
    uri_strip = stage_comic(strip, 'strip')
    print('  已放进 App 私有目录 files/srtest/（不需要存储权限）')

    print('=== 注入偏好（GPU 档 + 适宽）===')
    sh('shell', 'am', 'force-stop', PKG)
    # 先记下真机上原有的设置，跑完还原（真机是用户自己在用的，不能改完不管）
    before = sh('shell', 'run-as', PKG, 'cat', PREFS)
    saved = {k: (re.search(r'name="%s" value="([^"]*)"' % k, before) or [None, None])[1]
             for k in ('reader_super_res', 'fit_mode')}
    print('  原值:', saved)
    ok_level = set_pref('reader_super_res', '3')
    ok_fit = set_pref('fit_mode', '1')
    print('  reader_super_res=3 ->', ok_level, ' fit_mode=1 ->', ok_fit)
    if args.check_warmup:
        check_warmup(saved.get('reader_super_res'))

    def run_case(uri, title, level_pref):
        print('=== %s ===' % title)
        if level_pref is not None:
            sh('shell', 'am', 'force-stop', PKG)
            set_pref('reader_super_res', str(level_pref))
        clear_log()
        opened = open_comic(uri)
        if not opened:
            print('  ⚠ 没能打开阅读器（intent/点击没走通），后面的结论不可信')
        lg = logs()
        keep = [l for l in lg.splitlines() if ('SuperRes' in l or 'Anime4k' in l)]
        injected = any('level=3' in l for l in keep) if level_pref == 3 else True
        if level_pref == 3 and not injected:
            print('  ⚠ 偏好注入没生效（华为系常见）→ 改用 UI 点击设置')
            h = sh('shell', 'wm size')
            m = re.search(r'(\d+)x(\d+)', h)
            w, hh = (int(m.group(1)), int(m.group(2))) if m else (1080, 1920)
            tap(w / 2, hh / 2)                       # 呼出阅读器工具条
            time.sleep(1)
            tap_label('设置')
            tap_label('画质增强')
            tap_label('AI 超分')
            tap_label('完成')
            clear_log()
            open_comic(uri)
            lg = logs()
            keep = [l for l in lg.splitlines() if ('SuperRes' in l or 'Anime4k' in l)]
        png = os.path.join(args.out, title.replace('/', '_') + '.png')
        n = shot(png)
        print('  截图:', png, '(%d B)' % n)
        for l in keep[-8:]:
            print('   ', l.split(':', 3)[-1].strip() if ':' in l else l)
        ms = timings(keep)
        if ms:
            print('  耗时：' + ' / '.join('%d ms' % v for v in ms) +
                  '（同页多次是"重绘重算"）')
        return keep, png

    keep_small, png_small = run_case(uri_small, 'M_small', 3)
    if args.baseline:
        # 关掉超分、同一个页面再来一张，直接给"开/关"的画质差（边缘能量 + 灰度相关）
        keep_off, png_off = run_case(uri_small, 'M_small_off', 0)
        cmp_tool = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'superres_compare.py')
        cmp_png = os.path.join(args.out, 'compare_small.png')
        print('=== 开/关对比 ===')
        r = subprocess.run([sys.executable, cmp_tool, png_small, png_off, cmp_png],
                           capture_output=True)
        print((r.stdout + r.stderr).decode('utf-8', 'replace').strip())
    keep_strip, png_strip = run_case(uri_strip, 'S_strip', 3)

    def verdict(keep):
        txt = '\n'.join(keep)
        tier = re.search(r'档位 ([MS])', txt)
        tiled = '分块' in txt
        fb = '回落 CPU' in txt or 'GPU 超分不可用' in txt
        if tier:
            got = tier.group(1) + ('（分块）' if tiled else '（整页）')
        else:
            got = 'CPU（回落）' if fb else '未触发'
        return got, fb

    print('=== 结论 ===')
    t1, fb1 = verdict(keep_small)
    t2, fb2 = verdict(keep_strip)
    # 期望值随预算变化：整页装得下 → 整页；装不下但分块装得下 → 分块；都装不下 → 下一档
    print('  400×600 页  → %s' % t1)
    print('  560×2000 页 → %s' % t2)
    print('  产物目录:', args.out)

    # 还原真机原有设置（旧值可能本来就是"关"，那就还原成关）
    sh('shell', 'am', 'force-stop', PKG)
    for k, v in saved.items():
        # 原来没有这个键 → 置回默认 0（超分默认关、适配默认整页），别把实验值留在用户手机上
        set_pref(k, v if v is not None else '0')
    print('  已还原设置:', {k: (v if v is not None else '0(原无此键)') for k, v in saved.items()})
    return 0


if __name__ == '__main__':
    sys.exit(main())
