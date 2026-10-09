# -*- coding: utf-8 -*-
"""定位皮皮猫下载内容的真实落点。"""
import subprocess

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'


def sh(cmd):
    r = subprocess.run([ADB, '-s', SER, 'shell', cmd], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


PKG = '/sdcard/Android/data/com.gentle.ppcat'

print('=== 应用专属目录各子目录体积 ===')
print(sh("du -sh %s/* 2>/dev/null" % PKG))

print()
print('=== files 下所有 >50KB 的文件 ===')
print(sh("find %s/files -type f -size +50k 2>/dev/null | head -30" % PKG) or '(无)')

print()
print('=== cache 下所有 >50KB 的文件 ===')
print(sh("find %s/cache -type f -size +50k 2>/dev/null | head -30" % PKG) or '(无)')

print()
print('=== files 下的目录树（3 层）===')
print(sh("find %s/files -maxdepth 3 -type d 2>/dev/null" % PKG))

print()
print('=== 全盘最近 3 天修改的 >200KB 文件（含 Android/data）===')
out = sh("find /sdcard -type f -mtime -3 -size +200k 2>/dev/null | head -40")
print(out or '(无)')

print()
print('=== 验证 find 的 -size 参数是否可用 ===')
print(sh("find /sdcard/DCIM -type f -size +200k 2>/dev/null | head -5") or '(DCIM 无大文件或参数不支持)')
