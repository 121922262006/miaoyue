"""最小 WebDAV 服务（仅供本地联调进度同步用，不属于 App）。

实现 PROPFIND(Depth:1) / GET / PUT / MKCOL，Basic 认证。
用法: python dav_server.py [port] [root_dir]
"""
import base64
import os
import sys
import xml.sax.saxutils as saxutils
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, quote

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8099
ROOT = os.path.abspath(sys.argv[2] if len(sys.argv) > 2 else os.path.join(os.environ.get("TEMP", "/tmp"), "davroot"))
USER = "u"
PASS = "p"

os.makedirs(ROOT, exist_ok=True)
PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
<D:multistatus xmlns:D="DAV:">
{items}
</D:multistatus>"""


def local_path(url_path: str) -> str:
    p = unquote(url_path)
    # 客户端连的是 http://host:port/dav/...，把 /dav 前缀剥掉映射到 ROOT
    if p.startswith("/dav/"):
        p = p[len("/dav/"):]
    elif p == "/dav":
        p = ""
    rel = p.lstrip("/")
    out = os.path.abspath(os.path.join(ROOT, rel))
    if not out.startswith(ROOT):
        raise ValueError("path escape")
    return out


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):
        sys.stdout.write("[dav] %s %s\n" % (self.command, self.path))
        sys.stdout.flush()

    def _auth_ok(self) -> bool:
        hdr = self.headers.get("Authorization", "")
        if not hdr.startswith("Basic "):
            return False
        try:
            raw = base64.b64decode(hdr[6:]).decode("utf-8")
        except Exception:
            return False
        return raw == f"{USER}:{PASS}"

    def _deny(self):
        self.send_response(401)
        self.send_header("WWW-Authenticate", 'Basic realm="dav"')
        self.send_header("Content-Length", "0")
        self.end_headers()

    def _body(self) -> bytes:
        n = int(self.headers.get("Content-Length", 0))
        return self.rfile.read(n) if n else b""

    def do_PROPFIND(self):
        if not self._auth_ok():
            return self._deny()
        self._body()  # 请求体不需要
        target = local_path(self.path)
        if not os.path.isdir(target):
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        items = []
        base = self.path if self.path.endswith("/") else self.path + "/"
        entries = [("", True)] + [(n, os.path.isdir(os.path.join(target, n)))
                                  for n in sorted(os.listdir(target))]
        for name, is_dir in entries:
            href = quote(base + name + ("/" if is_dir and name else ""))
            items.append(
                "<D:response><D:href>%s</D:href><D:propstat><D:prop>"
                "<D:displayname>%s</D:displayname></D:prop>"
                "<D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
                % (saxutils.escape(href), saxutils.escape(name))
            )
        body = PROPFIND_BODY.format(items="\n".join(items)).encode("utf-8")
        self.send_response(207)
        self.send_header("Content-Type", "application/xml; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        if not self._auth_ok():
            return self._deny()
        target = local_path(self.path)
        if not os.path.isfile(target):
            self.send_response(404)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        data = open(target, "rb").read()
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_PUT(self):
        if not self._auth_ok():
            return self._deny()
        target = local_path(self.path)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        data = self._body()
        with open(target, "wb") as f:
            f.write(data)
        print("[dav] stored %s (%d bytes)" % (os.path.relpath(target, ROOT), len(data)))
        sys.stdout.flush()
        self.send_response(201)
        self.send_header("Content-Length", "0")
        self.end_headers()

    def do_MKCOL(self):
        if not self._auth_ok():
            return self._deny()
        os.makedirs(local_path(self.path), exist_ok=True)
        self.send_response(201)
        self.send_header("Content-Length", "0")
        self.end_headers()


if __name__ == "__main__":
    print(f"WebDAV on http://127.0.0.1:{PORT}/dav/  root={ROOT}  {USER}/{PASS}")
    sys.stdout.flush()
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
