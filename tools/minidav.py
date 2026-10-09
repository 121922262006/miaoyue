# -*- coding: utf-8 -*-
"""最小 WebDAV 服务器，只实现 RemoteClient 需要的 PROPFIND / GET / HEAD。

用途：给「喵阅」的网络来源功能做端到端验证。
模拟器通过 10.0.2.2 访问宿主机，所以监听 0.0.0.0:8081。
"""
import datetime
import os
import sys
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'comics'))
PORT = 8081
USER = 'demo'
PASS = 'demo123'


def http_date(ts):
    return datetime.datetime.utcfromtimestamp(ts).strftime('%a, %d %b %Y %H:%M:%S GMT')


class Handler(BaseHTTPRequestHandler):
    server_version = 'MiniWebDAV/1.0'

    def log_message(self, fmt, *args):
        sys.stderr.write('%s - %s\n' % (self.address_string(), fmt % args))

    # ---- 认证 ----
    def authed(self):
        import base64
        h = self.headers.get('Authorization', '')
        if not h.startswith('Basic '):
            return False
        try:
            u, _, p = base64.b64decode(h[6:]).decode('utf-8').partition(':')
        except Exception:
            return False
        return u == USER and p == PASS

    def need_auth(self):
        self.send_response(401)
        self.send_header('WWW-Authenticate', 'Basic realm="MiniWebDAV"')
        self.send_header('Content-Length', '0')
        self.end_headers()

    def local_path(self):
        path = urllib.parse.unquote(urllib.parse.urlparse(self.path).path)
        local = os.path.normpath(os.path.join(ROOT, path.lstrip('/')))
        if not local.startswith(ROOT):
            return None
        return local

    # ---- PROPFIND ----
    def do_PROPFIND(self):
        if not self.authed():
            return self.need_auth()
        local = self.local_path()
        if not local or not os.path.isdir(local):
            return self.send_error(404, 'Not Found')
        url_path = urllib.parse.urlparse(self.path).path.rstrip('/')

        items = [('', local, True)]
        for n in sorted(os.listdir(local)):
            p = os.path.join(local, n)
            items.append((n, p, os.path.isdir(p)))

        out = ['<?xml version="1.0" encoding="utf-8"?>', '<D:multistatus xmlns:D="DAV:">']
        for name, p, isdir in items:
            href = url_path + '/' + (urllib.parse.quote(name) if name else '')
            out.append('<D:response>')
            out.append('<D:href>%s</D:href>' % href)
            out.append('<D:propstat><D:prop>')
            out.append('<D:displayname>%s</D:displayname>' % name)
            if isdir:
                out.append('<D:resourcetype><D:collection/></D:resourcetype>')
            else:
                out.append('<D:resourcetype/>')
                out.append('<D:getcontentlength>%d</D:getcontentlength>' % os.path.getsize(p))
            out.append('<D:getlastmodified>%s</D:getlastmodified>' % http_date(os.path.getmtime(p)))
            out.append('</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>')
            out.append('</D:response>')
        out.append('</D:multistatus>')
        data = ''.join(out).encode('utf-8')

        self.send_response(207)
        self.send_header('Content-Type', 'application/xml; charset=utf-8')
        self.send_header('Content-Length', str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    # ---- GET / HEAD ----
    def do_HEAD(self):
        self.serve(head=True)

    def do_GET(self):
        self.serve(head=False)

    def serve(self, head):
        if not self.authed():
            return self.need_auth()
        local = self.local_path()
        if not local or not os.path.isfile(local):
            return self.send_error(404, 'Not Found')
        size = os.path.getsize(local)
        self.send_response(200)
        self.send_header('Content-Type', 'application/octet-stream')
        self.send_header('Content-Length', str(size))
        self.send_header('Last-Modified', http_date(os.path.getmtime(local)))
        self.end_headers()
        if head:
            return
        with open(local, 'rb') as f:
            while True:
                chunk = f.read(256 * 1024)
                if not chunk:
                    break
                self.wfile.write(chunk)


if __name__ == '__main__':
    print('MiniWebDAV serving %s' % ROOT)
    print('  http://0.0.0.0:%d/   user=%s pass=%s' % (PORT, USER, PASS))
    print('  模拟器里用 http://10.0.2.2:%d/' % PORT)
    ThreadingHTTPServer(('0.0.0.0', PORT), Handler).serve_forever()
