# -*- coding: utf-8 -*-
"""用户点了「迁移数据到外部储存」之后，看皮皮猫的数据到底搬到哪了。"""
import subprocess

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'


def sh(c):
    r = subprocess.run([ADB, '-s', SER, 'shell', c], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


print('=== 设备时间 ===')
print(sh('date'))

print()
print('=== /sdcard 上 30 分钟内修改的文件 ===')
out = sh('find /sdcard -type f -mmin -30 2>/dev/null')
lines = [l for l in out.splitlines() if l.strip()]
print(len(lines), '个')
for l in lines[:40]:
    print(' ', l)

print()
print('=== 皮皮猫各目录体积（对比之前：cache 33M / files 42K）===')
print(sh('du -sh /sdcard/Android/data/com.gentle.ppcat/* 2>/dev/null'))

print()
print('=== /sdcard/皮皮喵 全部内容（对比之前：只有 Crash/Backups/DownData）===')
print(sh("find '/sdcard/皮皮喵' -maxdepth 2 2>/dev/null"))
print()
print('各子目录体积:')
print(sh("du -sh '/sdcard/皮皮喵'/* 2>/dev/null"))

print()
print('=== 全盘找漫画容器 ===')
print(sh("find /sdcard -type f \\( -name '*.cbz' -o -name '*.cbr' -o -name '*.zip' \\) 2>/dev/null | head -20") or '(无)')

print()
print('=== 全盘找 1MB 以上的图片目录（下载的漫画通常是逐页图片）===')
print(sh("find /sdcard -type d -mmin -60 2>/dev/null | head -20") or '(60 分钟内没有新目录)')
