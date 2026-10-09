# -*- coding: utf-8 -*-
"""限定次数的滚动查找，避免沙箱超时。用法: python scrollfind.py <关键字> <次数>"""
import re, subprocess, os, time, sys

SER = os.environ.get("ADB_SERIAL", "2HMYD22331403589")
ADB = os.environ.get("ADB_BIN", r"C:\Users\17003\platform-tools\adb.exe")


def sh(*a):
    return subprocess.run([ADB, "-s", SER, "shell"] + list(a),
                          capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=20).stdout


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


TARGET = sys.argv[1]
N = int(sys.argv[2]) if len(sys.argv) > 2 else 5
for step in range(N):
    for txt, x1, y1, x2, y2 in nodes():
        if TARGET.lower() in txt.lower():
            print("FOUND:", txt, "at", (x1 + x2) // 2, (y1 + y2) // 2)
            sys.exit(0)
    sh("input", "swipe", "540", "2000", "540", "1250", "130")
    time.sleep(0.4)
print("MISS (after %d swipes)" % N)
