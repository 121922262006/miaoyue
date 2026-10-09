# -*- coding: utf-8 -*-
"""按实时位置填「添加网络来源」对话框。

键盘弹出会把对话框顶上去，固定坐标会错位，所以每次都重新抓一次语义树。
"""
import os, re, subprocess, sys, time

ADB = r'C:\Users\17003\platform-tools\adb.exe'
S = os.environ.get('ADB_SERIAL', 'emulator-5554')


def run(*a, t=60):
    return subprocess.run([ADB, '-s', S, *a], capture_output=True, timeout=t)


def nodes():
    run('shell', 'rm -f /sdcard/ui.xml')
    run('shell', 'uiautomator dump /sdcard/ui.xml')
    xml = run('shell', 'cat /sdcard/ui.xml').stdout.decode('utf-8', 'replace')
    out = []
    for m in re.finditer(r'<node\b[^>]*>', xml):
        tag = m.group(0)
        d = re.search(r'content-desc="([^"]*)"', tag)
        t = re.search(r'text="([^"]*)"', tag)
        b = re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
        c = re.search(r'class="([^"]*)"', tag)
        if not b:
            continue
        lab = (d.group(1) if d and d.group(1).strip() else (t.group(1) if t else '')).strip()
        out.append((lab, c.group(1) if c else '', tuple(int(b.group(i)) for i in (1, 2, 3, 4))))
    return out


def tap(x, y):
    run('shell', 'input', 'tap', str(x), str(y))
    time.sleep(0.8)


def find(sub, cls=None):
    for lab, c, b in nodes():
        if sub in lab and (cls is None or cls in c):
            return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2
    return None


def edittexts():
    return [((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)
            for lab, c, b in nodes() if 'EditText' in c]


if __name__ == '__main__':
    # 0) 先取消可能开着的对话框
    p = find('取消')
    if p:
        tap(*p)
        time.sleep(1)
    # 1) 打开添加对话框
    p = find('添加服务器')
    if not p:
        print('找不到「添加服务器」按钮'); sys.exit(1)
    tap(*p)
    time.sleep(2)

    values = ['PC-WebDAV', 'http://127.0.0.1:8081/', 'demo', 'demo123']
    for i, v in enumerate(values):
        boxes = edittexts()
        if i >= len(boxes):
            print('第 %d 个输入框不存在（共 %d 个）' % (i + 1, len(boxes))); break
        x, y = boxes[i]
        tap(x, y)
        run('shell', 'input', 'text', v)
        time.sleep(0.6)
        print('填入第 %d 个框: %s' % (i + 1, v))

    time.sleep(0.5)
    p = find('测试并保存')
    if p:
        tap(*p)
        print('已点「测试并保存」')
    else:
        print('找不到「测试并保存」')
