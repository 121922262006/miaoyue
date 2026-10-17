"""受控滑动：一次滑动 -> 等 -> 读 prefs + 截图，逐步观察 currentChapter/current 变化。

为什么需要它：之前连续多次 input swipe 的最终状态与预期不符（回退到第 1 章），
且工具栏「整页」变成「原始」说明有游离点击落到工具栏按钮上。
逐步走才能看清每一次手势到底产生了什么。
"""
import subprocess
import sys
import time

ADB = r"C:\Users\17003\platform-tools\adb.exe"
DEV = "127.0.0.1:16416"
PREFS = "shared_prefs/comic_reader.xml"


def sh(cmd):
    r = subprocess.run([ADB, "-s", DEV, "shell", cmd], capture_output=True)
    return ((r.stdout or b"") + (r.stderr or b"")).decode("utf-8", "replace")


def read_pos():
    out = sh("run-as com.dsh.comic cat " + PREFS)
    pos = "(无)"
    for line in out.split("\n"):
        if 'name="last_pos_' in line:
            # <string name="last_pos_xxx">0:12:0.0</string>
            inside = line.split(">", 1)[1].rsplit("<", 1)[0]
            pos = inside
    return pos


def swipes(y1, y2, dur, n=1, wait=1.5):
    for i in range(n):
        sh("input swipe 640 %d 640 %d %d" % (y1, y2, dur))
        time.sleep(wait)
        print("  滑 %d->%d 后 last_pos = %s" % (y1, y2, read_pos()))


if __name__ == "__main__":
    y1, y2, dur, n = (int(x) for x in sys.argv[1:5])
    print("起始 last_pos = %s" % read_pos())
    swipes(y1, y2, dur, n)
