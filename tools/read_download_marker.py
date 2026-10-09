# -*- coding: utf-8 -*-
"""读 .download 文件内容，并观察迁移是否还在继续。"""
import subprocess, time

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'
DD = '/sdcard/皮皮喵/DownData'
BIG = DD + '/48a06f41473a77b579088d9d99f4b893'


def sh(c):
    r = subprocess.run([ADB, '-s', SER, 'shell', c], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


print('=== 一个 .download 的内容 ===')
sub = sh('ls "%s" | grep -v Cover | head -1' % BIG)
print('章节目录:', sub)
print(sh('cat "%s/%s/.download" 2>/dev/null | head -c 1200' % (BIG, sub)))

print()
print('=== Cover 里有什么 ===')
print(sh('ls -la "%s/Cover" 2>/dev/null | head -8' % BIG))

print()
print('=== 体积观察（间隔 20 秒）===')
for i in range(3):
    print('  %s  DownData=%s  ppcat-cache=%s' % (
        sh('date +%H:%M:%S'),
        sh('du -sh %s 2>/dev/null' % DD).split('\t')[0],
        sh('du -sh /sdcard/Android/data/com.gentle.ppcat/cache 2>/dev/null').split('\t')[0]))
    if i < 2:
        time.sleep(20)

print()
print('=== 大头文件在哪（DownData 下 >50KB 的文件）===')
print(sh('find %s -type f -size +50k 2>/dev/null | head -20' % DD) or '(无)')

print()
print('=== 皮皮猫 cache 下 >200KB 的文件 ===')
print(sh('find /sdcard/Android/data/com.gentle.ppcat/cache -type f -size +200k 2>/dev/null | head -20') or '(无)')
