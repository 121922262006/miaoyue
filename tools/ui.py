# -*- coding: utf-8 -*-
"""模拟器 UI 助手：截图、抓语义树、按文字/描述点击。全部走二进制安全通道。

用法:
  python ui.py shot <输出png>
  python ui.py dump                 # 打印 content-desc / text 与坐标
  python ui.py tap <文字或描述>      # 命中即点（取节点中心）
  python ui.py tapxy <x> <y>
"""
import os, re, subprocess, sys, time

ADB = r'C:\Users\17003\platform-tools\adb.exe'
# 默认模拟器；用 ADB_SERIAL 环境变量可以切到真机
S = os.environ.get('ADB_SERIAL', 'emulator-5554')


def run(*a, t=90):
    try:
        return subprocess.run([ADB, '-s', S, *a], capture_output=True, timeout=t)
    except Exception:
        return None


def shot(path):
    b = run('exec-out', 'screencap', '-p', t=60)
    data = b.stdout if b else b''
    if data[:4] == b'\x89PNG':
        open(path, 'wb').write(data)
        return len(data)
    return 0


def nodes():
    for _ in range(3):
        run('shell', 'rm -f /sdcard/ui.xml', t=30)
        run('shell', 'uiautomator dump /sdcard/ui.xml', t=60)
        r = run('shell', 'cat /sdcard/ui.xml', t=60)
        xml = (r.stdout or b'').decode('utf-8', 'replace') if r else ''
        if '<hierarchy' in xml:
            out = []
            for m in re.finditer(r'<node\b[^>]*>', xml):
                tag = m.group(0)
                d = re.search(r'content-desc="([^"]*)"', tag)
                t_ = re.search(r'text="([^"]*)"', tag)
                b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
                cls = re.search(r'class="([^"]*)"', tag)
                lab = ''
                if d and d.group(1).strip():
                    lab = d.group(1)
                elif t_ and t_.group(1).strip():
                    lab = t_.group(1)
                lab = lab.replace('&#10;', ' ').strip()
                if lab and b:
                    out.append((lab, cls.group(1) if cls else '',
                                tuple(int(b.group(i)) for i in (1, 2, 3, 4))))
            return out
        time.sleep(1.2)
    return []


def tap_label(target, exact=False):
    for lab, cls, (x1, y1, x2, y2) in nodes():
        hit = (lab == target) if exact else (target in lab)
        if hit:
            x, y = (x1 + x2) // 2, (y1 + y2) // 2
            run('shell', 'input', 'tap', str(x), str(y), t=30)
            print('tapped %-30s @(%d,%d)' % (lab[:30], x, y))
            return True
    print('NOT FOUND:', target)
    return False


if __name__ == '__main__':
    cmd = sys.argv[1] if len(sys.argv) > 1 else 'dump'
    if cmd == 'shot':
        print('bytes =', shot(sys.argv[2]))
    elif cmd == 'dump':
        for lab, cls, b in nodes():
            print('%-46s %-34s %s' % (lab[:46], cls.split('.')[-1][:34], b))
    elif cmd == 'tap':
        tap_label(sys.argv[2])
    elif cmd == 'tapxy':
        run('shell', 'input', 'tap', sys.argv[2], sys.argv[3], t=30)
        print('tapped', sys.argv[2], sys.argv[3])
