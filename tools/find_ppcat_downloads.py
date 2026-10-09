# -*- coding: utf-8 -*-
"""在真机上找皮皮猫下载的漫画落在哪里。"""
import subprocess, sys

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'


def sh(cmd):
    r = subprocess.run([ADB, '-s', SER, 'shell', cmd], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


print('=== DownData 里各子目录的内容 ===')
dirs = sh("ls '/sdcard/皮皮喵/DownData'").split()
for d in dirs[:3]:
    print('--', d)
    print(sh("find '/sdcard/皮皮喵/DownData/%s' -maxdepth 1 | head -12" % d) or '(空)')

print()
print('=== 最近 12 小时修改过的文件（>100KB）===')
out = sh("find /sdcard -type f -mmin -720 -size +100k 2>/dev/null")
lines = [l for l in out.splitlines() if '/Android/data/' not in l and '/Android/media/' not in l]
for l in lines[:40]:
    print(' ', l)
print('  (共 %d 条)' % len(lines))

print()
print('=== 全盘搜皮皮猫可能用的漫画容器（.cbz/.zip/.pdf）===')
out2 = sh("find /sdcard -type f \\( -name '*.cbz' -o -name '*.cbr' -o -name '*.epub' \\) 2>/dev/null")
for l in out2.splitlines()[:40]:
    print(' ', l)
