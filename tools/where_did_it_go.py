# -*- coding: utf-8 -*-
"""确认皮皮猫刚下载的内容到底落在哪。"""
import subprocess

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'
PKG = '/sdcard/Android/data/com.gentle.ppcat'


def sh(c):
    r = subprocess.run([ADB, '-s', SER, 'shell', c], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


print('=== 设备时间 ===')
print(sh('date'))

print()
print('=== /sdcard 上 6 小时内修改的文件（全部，排除系统目录）===')
out = sh('find /sdcard -type f -mmin -360 2>/dev/null')
lines = [l for l in out.splitlines()
         if l.strip() and '/Android/data/com.huawei' not in l and '/.thumbnails' not in l]
print(len(lines), '个')
for l in lines[:50]:
    print(' ', l)

print()
print('=== 皮皮猫各子目录体积 ===')
print(sh('du -sh %s/* 2>/dev/null' % PKG))

print()
print('=== ImageCache 详情 ===')
print(sh('du -sh %s/cache/ImageCache 2>/dev/null' % PKG))
print('文件数:', sh('find %s/cache/ImageCache -type f 2>/dev/null | wc -l' % PKG))

print()
print('=== 公共目录 /sdcard/皮皮喵 各子目录体积 ===')
print(sh("du -sh '/sdcard/皮皮喵'/* 2>/dev/null"))
