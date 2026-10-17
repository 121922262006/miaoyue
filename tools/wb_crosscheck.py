"""MuMu 跨章验收助手：构造带目录的 ReaderActivity Intent。

要点（都是踩过的坑）：
- `--ei ch_index 0`：int 类型。用 `-e ch_index 0` 传的是 String，
  代码 getIntExtra 读到 -1，窗口永远不启用，看着像"代码没生效"。
- 整条 am 命令作为**一个字符串**传给设备端 shell，让设备解析引号；
  在 Git Bash -> adb 之间传 JSON 会被吃引号。
- ReaderActivity 在 debug 构建下 exported=true（manifestPlaceholders 注入）。
"""
import subprocess
import sys

ADB = r"C:\Users\17003\platform-tools\adb.exe"
DEV = "127.0.0.1:16416"
PKG = "com.dsh.comic"
FILES = "file:///data/user/0/com.dsh.comic/files/comics/"

BOOKS = {
    # 24 页，非私密 —— 当"当前章"
    "f1smoke": "fb3884943ec3d02971636a1f6959e677.cbz",
    # 6 页 —— DEBUG 冒充下一章（pageCount != 24 且 > 0 的第一个）
    "t1": "t1.cbz",
}

CH_JSON = '[{"t":"第一话 · 起","u":"u1"},{"t":"第二话 · 承","u":"u2"},{"t":"第三话 · 转","u":"u3"}]'


def sh(cmd: str) -> str:
    r = subprocess.run([ADB, "-s", DEV, "shell", cmd], capture_output=True)
    out = (r.stdout or b"") + (r.stderr or b"")
    return out.decode("utf-8", "replace")


def launch(book="f1smoke", ch_index=0, title="f1smoke",
           source_id="t", book_name="测试书"):
    uri = FILES + BOOKS[book]
    parts = [
        "am start -n %s/.ReaderActivity" % PKG,
        "--es uri '%s'" % uri,
        "--es title '%s'" % title,
        "--es kind ZIP",
        "--ei ch_index %d" % ch_index,
        "--es ch_json '%s'" % CH_JSON,
        "--es ch_source_id '%s'" % source_id,
        "--es ch_book_name '%s'" % book_name,
    ]
    cmd = " ".join(parts)
    print(">>> ", cmd[:160], "...")
    print(sh(cmd))


def screencap(path):
    r = subprocess.run(
        [ADB, "-s", DEV, "shell", "screencap -p /sdcard/_wb_shot.png"],
        capture_output=True)
    r = subprocess.run(
        [ADB, "-s", DEV, "pull", "/sdcard/_wb_shot.png", path],
        capture_output=True)
    return path


def swipe(x1, y1, x2, y2, ms):
    sh("input swipe %d %d %d %d %d" % (x1, y1, x2, y2, ms))


if __name__ == "__main__":
    act = sys.argv[1] if len(sys.argv) > 1 else "launch"
    if act == "launch":
        kw = {}
        for a in sys.argv[2:]:
            k, v = a.split("=", 1)
            kw[k] = int(v) if v.lstrip("-").isdigit() else v
        launch(**kw)
    elif act == "sh":
        print(sh(" ".join(sys.argv[2:])))
    elif act == "shot":
        screencap(sys.argv[2])
