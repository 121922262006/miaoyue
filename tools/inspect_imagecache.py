# -*- coding: utf-8 -*-
"""看清皮皮猫的 ImageCache 结构，判断能不能给喵阅用。"""
import subprocess

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'
PKG = '/sdcard/Android/data/com.gentle.ppcat'


def sh(cmd):
    r = subprocess.run([ADB, '-s', SER, 'shell', cmd], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


print('=== 是否 root ===')
print(sh("su -c id 2>&1 | head -2") or '(无 su)')

print()
print('=== ImageCache 体积与文件数 ===')
print(sh("du -sh %s/cache/ImageCache 2>/dev/null" % PKG))
print('文件数:', sh("find %s/cache/ImageCache -type f 2>/dev/null | wc -l" % PKG))

print()
print('=== ImageCache 目录结构（2 层）===')
print(sh("find %s/cache/ImageCache -maxdepth 2 2>/dev/null | head -25" % PKG))

print()
print('=== 随便挑几个文件看类型 ===')
print(sh("ls -la %s/cache/ImageCache 2>/dev/null | head -12" % PKG))

print()
print('=== 私有内部存储能不能读 ===')
print(sh("ls /data/data/com.gentle.ppcat 2>&1 | head -3"))

print()
print('=== 最近 1 天修改的文件（全盘，不限大小）===')
print(sh("find %s -type f -mtime -1 2>/dev/null | head -20" % PKG) or '(无)')
