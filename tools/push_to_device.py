# -*- coding: utf-8 -*-
"""推送测试漫画到任意设备（用 Python 传参，避免 PowerShell 的 ANSI 编码把中文名搞坏）。"""
import os, subprocess, sys

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = sys.argv[1] if len(sys.argv) > 1 else 'emulator-5554'
DEST = sys.argv[2] if len(sys.argv) > 2 else '/sdcard/Comics'
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
SRC = os.path.join(ROOT, 'comics')


def run(args):
    r = subprocess.run([ADB, '-s', SER] + args, capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


run(['shell', 'mkdir', '-p', DEST])
for name in sorted(os.listdir(SRC)):
    p = os.path.join(SRC, name)
    out = run(['push', p, DEST + '/']).splitlines()
    print('%-26s -> %s' % (name, out[-1] if out else '?'))
print('--- 设备上的内容 ---')
print(run(['shell', 'ls', '-1', DEST]))
