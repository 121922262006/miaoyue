# -*- coding: utf-8 -*-
"""看清 DownData 里现在有什么 —— 能不能直接给喵阅读。"""
import subprocess

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = '2HMYD22331403589'
DD = '/sdcard/皮皮喵/DownData'


def sh(c):
    r = subprocess.run([ADB, '-s', SER, 'shell', c], capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


print('=== 每个哈希目录的体积 ===')
print(sh('du -sh %s/* 2>/dev/null' % DD))

print()
print('=== 最大那个目录的完整结构 ===')
big = sh('du -s %s/* 2>/dev/null | sort -rn | head -1' % DD).split('\t')[-1]
print('目录:', big)
print(sh('find "%s" -maxdepth 3 2>/dev/null | head -40' % big))

print()
print('=== 里面文件的类型与大小 ===')
print(sh('ls -la "%s"/*/ 2>/dev/null | head -30' % big))

print()
print('=== 新出现的目录 07d0... 内容 ===')
print(sh('find %s/07d048192e6ad5b760c4e90a60eda120 -maxdepth 3 2>/dev/null | head -30' % DD))

print()
print('=== 统计：DownData 下各种文件数量 ===')
print('全部文件:', sh('find %s -type f 2>/dev/null | wc -l' % DD))
print('图片:', sh("find %s -type f \\( -name '*.jpg' -o -name '*.png' -o -name '*.webp' -o -name '*.jpeg' \\) 2>/dev/null | wc -l" % DD))
print('其它:', sh("find %s -type f ! -name '*.jpg' ! -name '*.png' ! -name '*.webp' ! -name '*.jpeg' 2>/dev/null | head -15" % DD))
