# -*- coding: utf-8 -*-
"""推送测试漫画到模拟器。

注意：本模拟器实例的 /sdcard 建不了中文名文件（push 报成功但文件不出现），
所以先在本地复制成 ASCII 名再推。App 本身不受影响。
"""
import os, shutil, subprocess, tempfile

ADB = r'C:\Users\17003\platform-tools\adb.exe'
SER = 'emulator-5554'
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..'))
SRC = os.path.join(ROOT, 'comics')

ASCII = {
    '测试漫画 普通24页.cbz': 'test_normal_24.cbz',
    '测试漫画 条漫8页.cbz': 'test_webtoon_8.cbz',
    '测试漫画 12页.pdf': 'test_12.pdf',
}
FOLDER_ASCII = 'test_images_10'


def run(args):
    r = subprocess.run([ADB, '-s', SER] + args, capture_output=True)
    return (r.stdout + r.stderr).decode('utf-8', 'replace').strip()


run(['shell', 'rm', '-rf', '/sdcard/Comics'])
run(['shell', 'mkdir', '-p', '/sdcard/Comics'])

tmp = tempfile.mkdtemp(prefix='comics_')
for cn, en in ASCII.items():
    s = os.path.join(SRC, cn)
    if os.path.isfile(s):
        d = os.path.join(tmp, en)
        shutil.copy2(s, d)
        print(en, '->', run(['push', d, '/sdcard/Comics/']).splitlines()[-1])

for d in os.listdir(SRC):
    p = os.path.join(SRC, d)
    if os.path.isdir(p):
        print(FOLDER_ASCII + '/', '->', run(['push', p, '/sdcard/Comics/' + FOLDER_ASCII]).splitlines()[-1])

shutil.rmtree(tmp, ignore_errors=True)
print('--- 设备上 ---')
print(run(['shell', 'ls', '-1', '/sdcard/Comics']))
