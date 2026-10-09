#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
本地假漫画站（给喵阅的下载/规则链路做确定性测试）。

为什么需要它：真实漫画站在模拟器上时通时不通，而"下载队列"这类功能必须能**确定性复现**
（下载、重试、取消、退出界面后是否继续、半成品清理）。这个服务按喵阅源规则的 JSON 口径
返回搜索/详情/章节/图片，并且**每张图故意慢 300ms**，好让测试有机会在下载中途按返回键。

用法：
    python tools/fake_comic_site.py            # 监听 0.0.0.0:8077
    python tools/fake_comic_site.py --port 8077 --delay 0.3 --pages 6

配合：
    adb reverse tcp:8077 tcp:8077       # 让设备的 127.0.0.1:8077 指向本机
    再把 tools/local_test_source.json 注入设备的 files/sources.json
"""

import argparse
import io
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

try:
    from PIL import Image, ImageDraw
except ImportError:  # 没有 Pillow 时退回最小 JPEG（仍可被 BitmapFactory 识别）
    Image = None

PORT = 8077
IMG_DELAY = 0.3
PAGES = 6
REQUIRE_UA = ""   # 非空时，/img/* 只接受 User-Agent 含该串的请求（用来验证"取图是否带源级 UA"）

# 一张极小的合法 JPEG（1x1 灰点），仅在没有 Pillow 时使用
FALLBACK_JPEG = bytes.fromhex(
    "ffd8ffe000104a46494600010100000100010000ffdb004300"
    "080606070605080707070909080a0c140d0c0b0b0c191213"
    "0f141d1a1f1e1d1a1c1c20242e2720222c231c1c2837292c"
    "30313434341f27393d38323c2e333432ffc0000b08000100"
    "0101011100ffc4001400010000000000000000000000000000"
    "0009ffc4001410010000000000000000000000000000000000"
    "ffda0008010100003f00d2cf20ffd9"
)


def make_jpeg(chapter: int, page: int) -> bytes:
    """生成一张能一眼看出是第几章第几页的小图（也便于人工核对下载结果）。"""
    if Image is None:
        return FALLBACK_JPEG
    img = Image.new("RGB", (480, 720), (250, 250, 245))
    d = ImageDraw.Draw(img)
    d.rectangle([8, 8, 471, 711], outline=(30, 90, 200), width=6)
    d.text((40, 60), f"CH{chapter} PAGE {page}", fill=(200, 30, 30))
    d.text((40, 120), "fake comic site", fill=(60, 60, 60))
    # 一点随页变化的图形，避免所有页被感知哈希判成同一页
    for i in range(page):
        d.rectangle([60 + i * 40, 300, 90 + i * 40, 420], fill=(20 + i * 20, 120, 90))
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=80)
    return buf.getvalue()


def host_of(handler) -> str:
    """用请求头里的 Host 拼绝对地址 —— 设备通过 adb reverse 访问时是 127.0.0.1:8077。"""
    return handler.headers.get("Host", f"127.0.0.1:{PORT}")


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # 精简日志
        sys.stderr.write("[fake] %s\n" % (fmt % args))

    def _json(self, obj):
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _jpeg(self, data: bytes):
        self.send_response(200)
        self.send_header("Content-Type", "image/jpeg")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        host = host_of(self)

        # ---- 搜索：ruleSearchList=$.data / Name=name / Author=author / NoteUrl=url ----
        if u.path == "/search":
            key = (q.get("q") or q.get("keyword") or [""])[0]
            time.sleep(0.2)  # 模拟网络
            if q.get("deep"):
                # 深层嵌套形态：给 `..`（递归下降）路径用的语料
                # 源规则：list=$..items[*]、name=..title、url=..link
                return self._json({
                    "result": {
                        "wrapper": {
                            "items": [
                                {
                                    "meta": {
                                        "title": f"深层嵌套漫画 {key or 'all'}",
                                        "link": f"http://{host}/book/1",
                                    }
                                }
                            ]
                        }
                    }
                })
            items = [
                {
                    "name": f"本地测试漫画 {key or 'all'}",
                    "author": "tester",
                    "url": f"http://{host}/book/1",
                }
            ]
            return self._json({"data": items})

        # ---- 详情：bookName + chapterList/Name/Url ----
        if u.path.startswith("/book/"):
            bid = u.path.rsplit("/", 1)[-1]
            chapters = [
                {"name": f"第{i + 1:02d}话", "url": f"http://{host}/chapter/{bid}-{i + 1}"}
                for i in range(2)
            ]
            return self._json({"data": {"name": f"本地测试漫画{bid}", "chapters": chapters}})

        # ---- 章节取图：ruleBookContent=$.data（字符串数组最省事、最不容易踩路径语法）----
        if u.path.startswith("/chapter/"):
            cid = u.path.rsplit("/", 1)[-1]
            pages = [f"http://{host}/img/{cid}/{n + 1}.jpg" for n in range(PAGES)]
            return self._json({"data": pages})

        # ---- 图片：故意慢，便于测"下载中途退出界面" ----
        if u.path.startswith("/img/"):
            ua = self.headers.get("User-Agent", "")
            sys.stderr.write("[fake] img UA=%r referer=%r\n" % (ua, self.headers.get("Referer", "")))
            if REQUIRE_UA and REQUIRE_UA not in ua:
                sys.stderr.write("[fake] 拒绝：UA 不含 %r\n" % REQUIRE_UA)
                self.send_response(403)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            parts = u.path.strip("/").split("/")
            try:
                chapter = int(parts[1].split("-")[-1])
                page = int(parts[2].split(".")[0])
            except (IndexError, ValueError):
                chapter, page = 1, 1
            time.sleep(IMG_DELAY)
            return self._jpeg(make_jpeg(chapter, page))

        self.send_response(404)
        self.send_header("Content-Length", "0")
        self.end_headers()


def main():
    global PORT, IMG_DELAY, PAGES, REQUIRE_UA
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8077)
    ap.add_argument("--delay", type=float, default=0.3, help="每张图的延迟秒数")
    ap.add_argument("--pages", type=int, default=6, help="每章页数")
    ap.add_argument("--require-ua", default="", help="非空时 /img/* 只接受含该串的 User-Agent")
    a = ap.parse_args()
    PORT, IMG_DELAY, PAGES = a.port, a.delay, a.pages
    global REQUIRE_UA
    REQUIRE_UA = a.require_ua

    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    print(f"假漫画站已启动: http://127.0.0.1:{PORT}/  每图延迟 {IMG_DELAY}s，每章 {PAGES} 页", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
