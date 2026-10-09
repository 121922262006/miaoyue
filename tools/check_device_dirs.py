# -*- coding: utf-8 -*-
"""看真机上有哪些下载目录 / 存储卡，以及有没有现成的漫画文件。"""
import subprocess

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'


def sh(c):
    r = subprocess.run([ADB, '-s', SER, 'shell', c], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


print('=== /sdcard 顶层 ===')
print(sh('ls -1 /sdcard'))

print()
print('=== /storage 挂载点（外插卡会在这里）===')
print(sh('ls -1 /storage'))

print()
print('=== SD 卡容量信息 ===')
print(sh('sm list-volumes all 2>/dev/null') or '(无)')

print()
print('=== 迅雷 / 夸克 / 下载目录 ===')
for d in ['ThunderDownload', 'XunLei', '迅雷下载', 'QuarkDownloads', 'Download', 'Downloads', 'Books', 'Comics', '漫画']:
    out = sh('ls -d /sdcard/%s 2>/dev/null' % d)
    if out:
        n = sh('find /sdcard/%s -maxdepth 2 2>/dev/null | wc -l' % d)
        print('  %-18s 存在（%s 项）' % (d, n))

print()
print('=== Download 下有什么 ===')
print(sh('ls -1 /sdcard/Download 2>/dev/null'))

print()
print('=== 全盘找漫画文件 ===')
out = sh("find /sdcard -type f \\( -name '*.cbz' -o -name '*.cbr' -o -name '*.pdf' \\) 2>/dev/null | head -30")
print(out or '(无)')
