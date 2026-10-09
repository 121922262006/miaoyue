# -*- coding: utf-8 -*-
"""在书架里找 TallSlice：一路下滑到底，每屏 dump 一次，命中就报坐标。"""
import re, subprocess, os, time, sys

SER = os.environ.get("ADB_SERIAL", "2HMYD22331403589")
ADB = os.environ.get("ADB_BIN", r"C:\Users\17003\platform-tools\adb.exe")


def sh(*a):
    return subprocess.run([ADB, "-s", SER, "shell"] + list(a),
                          capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=30).stdout


def nodes():
    sh("rm", "-f", "/sdcard/ui.xml")
    sh("uiautomator", "dump", "/sdcard/ui.xml")
    x = sh("cat", "/sdcard/ui.xml")
    out = []
    for tag in re.findall(r'<node\b[^>]*>', x):
        t = re.search(r'\btext="([^"]*)"', tag)
        b = re.search(r'\bbounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', tag)
        if not (t and b):
            continue
        out.append((t.group(1), int(b.group(1)), int(b.group(2)),
                    int(b.group(3)), int(b.group(4))))
    return out


TARGET = sys.argv[1] if len(sys.argv) > 1 else "TallSlice"
found = None
for step in range(40):
    ns = nodes()
    for txt, x1, y1, x2, y2 in ns:
        if TARGET.lower() in txt.lower():
            found = (txt, (x1 + x2) // 2, (y1 + y2) // 2)
            break
    if found:
        break
    # 先确认是不是到底了（没有再新增内容）
    sh("input", "swipe", "540", "2050", "540", "1200", "140")
    time.sleep(0.3)

if found:
    print("FOUND:", found[0], "at", found[1], found[2])
else:
    print("NOT FOUND after 40 swipes")
