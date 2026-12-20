#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""colorize_server.py 的纯逻辑单测（不起服务、不绑端口、不碰模型）。

直接跑：
    <venv>/Scripts/python.exe tools/colorize_server_test.py
或（仓库根目录下）：
    python -m unittest tools.colorize_server_test -v

覆盖：参考页 LRU 逐出序 / 访问续命 / 重复上传不重复占槽 / 局部引用在逐出后存活 /
res·ensemble 参数钳制 / 彩页判定灰度与彩色 / 请求体长度校验与短读识别。
"""
from __future__ import annotations

import io
import json
import socket
import sys
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace

# 兼容 `python -m unittest tools.colorize_server_test` 这种从仓库根目录跑的方式：
# 此时脚本目录不在 sys.path 上，先把 tools 目录补上再 import 被测模块。
sys.path.insert(0, str(Path(__file__).resolve().parent))

import numpy as np
from PIL import Image

import colorize_server as cs


def _png(pixel=(200, 120, 90), size=(2, 2)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", size, pixel).save(buf, format="PNG")
    return buf.getvalue()


def _oversize_png() -> bytes:
    """单色大图 PNG：解压后 > MAX_SOURCE_PIXELS，纯色压缩后只有几十 KB，不新增依赖。"""
    buf = io.BytesIO()
    Image.new("RGB", (2830, 2830), (200, 120, 90)).save(buf, format="PNG")
    return buf.getvalue()


def _engine() -> cs.ColorizeEngine:
    # 不传模型路径：用例只碰参考页缓存，ensure_model 不会被真正触发。
    return cs.ColorizeEngine(None, None, None, None)


class RefLruTest(unittest.TestCase):
    def test_keeps_most_recent_two(self):
        e = _engine()
        e.set_ref("a", _png())
        e.set_ref("b", _png())
        e.set_ref("c", _png())  # a 最久未用 → 逐出

        self.assertFalse(e.has_ref("a"))
        self.assertTrue(e.has_ref("b"))
        self.assertTrue(e.has_ref("c"))
        self.assertEqual(sorted(e.refs), ["b", "c"])

    def test_touch_keeps_hot_book(self):
        e = _engine()
        e.set_ref("a", _png())
        e.set_ref("b", _png())
        self.assertTrue(e.has_ref("b"))  # 访问 b → b 排末尾，a 变最久未用
        e.set_ref("c", _png())

        self.assertTrue(e.has_ref("b"))
        self.assertFalse(e.has_ref("a"))
        self.assertTrue(e.has_ref("c"))

    def test_reupload_same_book_does_not_duplicate_slot(self):
        e = _engine()
        e.set_ref("a", _png((200, 120, 90)))
        e.set_ref("a", _png((10, 200, 200)))
        self.assertEqual(len(e.refs), 1)
        ref = e.get_ref("a")
        self.assertEqual(ref.shape, (2, 2, 3))

    def test_local_reference_survives_eviction(self):
        e = _engine()
        e.set_ref("x", _png())
        local = e.get_ref("x")
        # 再塞进两本，把 x 从缓存里挤掉
        e.set_ref("y", _png())
        e.set_ref("z", _png())
        self.assertFalse(e.has_ref("x"))
        # 正在处理的请求手里的局部引用还活着：数组完整、可读取
        self.assertIsInstance(local, np.ndarray)
        self.assertEqual(local.shape, (2, 2, 3))
        self.assertEqual(local.dtype, np.uint8)

    def test_missing_ref_raises_control_flow(self):
        e = _engine()
        self.assertIsNone(e.get_ref("nobook"))
        with self.assertRaises(cs.RefMissingError):
            # get_ref 在 ensure_model 之后才取；模型加载失败会被吞成 load_error，
            # 这里没有参考页，照样抛 RefMissingError 走 428 控制流。
            e.colorize("nobook", 576, 1, Image.new("RGB", (4, 4)))

    def test_concurrent_ref_access_no_raise(self):
        e = _engine()
        errors: list[Exception] = []

        def worker(tag: str) -> None:
            try:
                for i in range(50):
                    e.set_ref(f"{tag}-{i % 3}", _png())
                    e.has_ref(f"{tag}-{i % 3}")
                    e.get_ref(f"{tag}-{i % 3}")
            except Exception as ex:  # noqa: BLE001
                errors.append(ex)

        threads = [threading.Thread(target=worker, args=(f"t{j}",)) for j in range(4)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        self.assertEqual(errors, [])

    def test_concurrent_local_ref_survives_eviction(self):
        # 并发路径显式钉住：缓存被新槽位挤占、x 被逐出后，推理线程手里持有的
        # 局部 refs 数组仍完整可读，缓存里已是新槽位。
        e = _engine()
        e.set_ref("x", _png())
        local = e.get_ref("x")
        errors: list[Exception] = []

        def evictor() -> None:
            try:
                for i in range(50):
                    e.set_ref(f"slot-{i}", _png())
            except Exception as ex:  # noqa: BLE001
                errors.append(ex)

        t = threading.Thread(target=evictor)
        t.start()
        for _ in range(50):
            self.assertEqual(local.shape, (2, 2, 3))
            self.assertEqual(local.dtype, np.uint8)
        t.join()
        self.assertEqual(errors, [])
        self.assertFalse(e.has_ref("x"))
        self.assertEqual(local.shape, (2, 2, 3))


class ParseParamsTest(unittest.TestCase):
    def test_res_falls_back_to_default(self):
        self.assertEqual(cs._parse_res({"res": ["512"]}), 512)
        self.assertEqual(cs._parse_res({"res": ["999"]}), 576)    # 越界 → 默认
        self.assertEqual(cs._parse_res({"res": ["abc"]}), 576)   # 非数字 → 默认
        self.assertEqual(cs._parse_res({}), 576)

    def test_ensemble_bounds(self):
        self.assertEqual(cs._parse_ensemble({"ensemble": ["8"]}), 8)
        self.assertEqual(cs._parse_ensemble({"ensemble": ["0"]}), 1)
        self.assertEqual(cs._parse_ensemble({"ensemble": ["99"]}), 1)
        self.assertEqual(cs._parse_ensemble({"ensemble": ["x"]}), 1)
        self.assertEqual(cs._parse_ensemble({}), 1)


class ColorGateTest(unittest.TestCase):
    def test_gray_image_is_not_colored(self):
        gray = Image.new("RGB", (32, 32), (128, 128, 128))
        self.assertFalse(cs._is_colored(gray))

    def test_red_image_is_colored(self):
        red = Image.new("RGB", (32, 32), (255, 0, 0))
        self.assertTrue(cs._is_colored(red))


class BodyReaderTest(unittest.TestCase):
    """`Handler._body` 的长度校验：非法/负数/超限/短读都必须落到 400，不把脏数据留给解码。"""

    class _Stub:
        """只凑 `_body` 用到的两个属性，不起真实 HTTP 连接。"""

        def __init__(self, headers: dict, payload: bytes):
            self.headers = headers
            self.rfile = io.BytesIO(payload)

    def _read(self, headers: dict, payload: bytes) -> bytes:
        return cs.Handler._body(self._Stub(headers, payload))

    def test_missing_length_is_empty(self):
        self.assertEqual(self._read({}, b""), b"")

    def test_zero_length_is_empty(self):
        self.assertEqual(self._read({"Content-Length": "0"}, b""), b"")

    def test_valid_length_reads_body(self):
        body = b"abc"
        self.assertEqual(self._read({"Content-Length": str(len(body))}, body), body)

    def test_non_numeric_length_rejected(self):
        with self.assertRaises(ValueError):
            self._read({"Content-Length": "abc"}, b"abc")

    def test_negative_length_rejected(self):
        with self.assertRaises(ValueError):
            self._read({"Content-Length": "-1"}, b"abc")

    def test_oversized_length_rejected(self):
        big = str(cs.MAX_BODY_BYTES + 1)
        with self.assertRaises(ValueError):
            self._read({"Content-Length": big}, b"abc")

    def test_short_read_rejected(self):
        # 声明 5 字节只到 2 字节：必须判成不完整，不能把半截 body 往下传
        with self.assertRaises(ValueError):
            self._read({"Content-Length": "5"}, b"ab")


# ---------------------------------------------------------------- 桩模型测试


class _StubCd:
    """桩的 cd_colorize：不依赖真实权重，钉住 res/seed/全局量还原与平均口径。"""

    EVAL_SIZE = 512
    LATENT = 64
    unletterbox = True

    def __init__(self):
        self.calls: list[dict] = []
        self.boom_on_seed: int | None = None

    def colorize_panels(self, model, page_rgb, ref_rgb, boxes, steps=8, gs=5.0,
                        seed=0, verbose=False):
        h, w = page_rgb.shape[:2]
        canvas = np.full((h, w, 3), 255, np.uint8)
        for (x0, y0, x1, y1) in boxes:
            v = (60 + seed * 40) % 256
            canvas[y0:y1, x0:x1] = (v, v // 2, 255 - v)
        self.calls.append({
            "seed": seed, "size": self.EVAL_SIZE,
            "unletterbox": self.unletterbox, "boxes": boxes,
        })
        if self.boom_on_seed == seed:
            raise RuntimeError("stub boom")
        return canvas, {}

    def finalize(self, page_rgb, cd_page, ref_rgb, gain=True, fix_paper=True):
        return cd_page.copy(), "stub"

    def content_box(self, w, h, size):
        return 0, 0, w, h


class _StubPanelSplit:
    @staticmethod
    def find_panels(page_rgb):
        return [(0, 0, page_rgb.shape[1], page_rgb.shape[0])]


class StubEngineTest(unittest.TestCase):
    """桩模型端到端：不依赖 cd_colorize / 权重是否可导入，钉住引擎与 handler 逻辑。"""

    def setUp(self):
        self._old_panel = sys.modules.get("panel_split")
        sys.modules["panel_split"] = _StubPanelSplit

    def tearDown(self):
        if self._old_panel is None:
            sys.modules.pop("panel_split", None)
        else:
            sys.modules["panel_split"] = self._old_panel

    def _engine(self, stub: _StubCd) -> cs.ColorizeEngine:
        e = cs.ColorizeEngine(None, None, None, None)
        e.mod = stub
        e.model = object()
        return e

    def _handler(self, engine, headers: dict, payload: bytes):
        h = cs.Handler.__new__(cs.Handler)
        h.engine = engine
        h.headers = headers
        h.rfile = io.BytesIO(payload)
        h.command = "POST"
        h.wfile = io.BytesIO()
        h.responses = []
        h.close_connection = False

        def _send(code, body, ctype):
            h.responses.append((code, body, ctype))

        def _text(code, s):
            h.responses.append((code, s.encode("utf-8", "replace"),
                               "text/plain; charset=utf-8"))

        def _close_after():
            h.close_connection = True

        h._send = _send
        h._text = _text
        h._close_after = _close_after
        return h

    # ---- 引擎 ----------------------------------------------------

    def test_colorize_averages_seeds_and_restores_globals(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.set_ref("book", _png())
        page = Image.new("RGB", (8, 8), (128, 128, 128))
        png = e.colorize("book", 576, 2, page)

        self.assertEqual(len(stub.calls), 2)
        # res 真生效：swap 期间 EVAL_SIZE=576；退出后还原成桩初值
        self.assertEqual(stub.calls[0]["size"], 576)
        self.assertEqual(stub.EVAL_SIZE, 512)
        self.assertEqual(stub.LATENT, 64)
        self.assertIs(stub.unletterbox, True)

        # 两个 seed 的 raw 输出逐通道平均：seed0 (60,30,195)、seed1 (100,50,155) → (80,40,175)
        out = np.asarray(Image.open(io.BytesIO(png)).convert("RGB"))
        np.testing.assert_allclose(out[0, 0], [80, 40, 175], atol=1)

    def test_missing_ref_raises_with_stub_model(self):
        # 不依赖"环境里 cd_colorize 导入失败"这条路径：模型已就位，缺参考页照样 428。
        stub = _StubCd()
        e = self._engine(stub)
        with self.assertRaises(cs.RefMissingError):
            e.colorize("nobook", 576, 1, Image.new("RGB", (4, 4)))

    def test_inference_exception_restores_globals(self):
        stub = _StubCd()
        stub.boom_on_seed = 0
        e = self._engine(stub)
        e.set_ref("book", _png())
        with self.assertRaises(RuntimeError):
            e.colorize("book", 576, 1, Image.new("RGB", (4, 4)))
        # 推理抛异常走 finally：全局量必须还原，不能把 576/LATENT 留在模块上
        self.assertEqual(stub.EVAL_SIZE, 512)
        self.assertEqual(stub.LATENT, 64)
        self.assertIs(stub.unletterbox, True)

    def test_ref_cache_keys_stay_consistent(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.set_ref("a", _png())
        e.set_ref("b", _png())
        e.set_ref("c", _png())
        self.assertEqual(sorted(e.refs), ["b", "c"])
        # 参考页只存解码后的像素数组，不再留一份只写不读的原始字节副本
        self.assertFalse(hasattr(e, "ref_bytes"))

    def test_source_pixel_cap(self):
        self.assertTrue(cs._within_source_pixels(SimpleNamespace(width=2000, height=2000)))
        self.assertFalse(cs._within_source_pixels(SimpleNamespace(width=4000, height=2001)))

    def test_oversize_ref_rejected_before_cache(self):
        e = self._engine(_StubCd())
        with self.assertRaises(cs.SourceTooLargeError):
            e.set_ref("big", _oversize_png())
        # 超限参考页必须在入缓存之前拦下，LRU 槽位不被占
        self.assertFalse(e.has_ref("big"))
        self.assertEqual(len(e.refs), 0)

    # ---- handler 端到端 ------------------------------------------

    def test_handler_colorize_200_with_stub_engine(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.set_ref("book", _png())
        payload = _png((128, 128, 128), (8, 8))
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {"book": ["book"]})
        self.assertEqual(h.responses[0][0], 200)
        self.assertTrue(h.responses[0][2].startswith("image/"))

    def test_handler_colorize_428_when_no_ref(self):
        stub = _StubCd()
        e = self._engine(stub)
        payload = _png((128, 128, 128), (8, 8))
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {"book": ["nobook"]})
        self.assertEqual(h.responses[0][0], 428)

    def test_handler_colorize_428_drains_body_before_response(self):
        # 428 分支在 _body() 之前就回包：必须先把 Content-Length 指定的 body 读完
        # 丢弃，否则内核 RST 会把响应冲掉（客户端 Connection reset，而不是 428）。
        stub = _StubCd()
        e = self._engine(stub)
        payload = b"x" * 4000
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {"book": ["nosuch"]})
        self.assertEqual(h.responses[0][0], 428)
        self.assertTrue(h.close_connection)
        # body 已被排空：rfile 游标走到末尾，没有残留字节留给下一个请求
        self.assertEqual(h.rfile.tell(), len(payload))

    def test_handler_colorize_204_colored_page(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.set_ref("book", _png())
        payload = _png((255, 0, 0), (8, 8))  # 红页 → 204，原样保留
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {"book": ["book"]})
        self.assertEqual(h.responses[0][0], 204)

    def test_handler_colorize_400_bad_body(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.set_ref("book", _png())
        payload = b"not-an-image"
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {"book": ["book"]})
        self.assertEqual(h.responses[0][0], 400)
        self.assertTrue(h.close_connection)

    def test_handler_colorize_400_missing_book(self):
        stub = _StubCd()
        e = self._engine(stub)
        payload = _png((128, 128, 128), (8, 8))
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {})
        self.assertEqual(h.responses[0][0], 400)

    def test_handler_colorize_413_oversize_page(self):
        # 8MP 上限的 handler 路径桩测：解压 >8MP 的小体积 PNG，必须回 413、
        # 关连接，且推理未被触发。
        stub = _StubCd()
        e = self._engine(stub)
        e.set_ref("book", _png())
        payload = _oversize_png()
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {"book": ["book"]})
        self.assertEqual(h.responses[0][0], 413)
        self.assertIn("像素", h.responses[0][1].decode("utf-8"))
        self.assertTrue(h.close_connection)
        self.assertEqual(stub.calls, [])


class HttpHandlerTest(unittest.TestCase):
    """/set_ref、/status、load_error 503 与连接头的桩端到端：不碰模型，钉住 handler 分支。"""

    def _engine(self, stub: _StubCd) -> cs.ColorizeEngine:
        e = cs.ColorizeEngine(None, None, None, None)
        e.mod = stub
        e.model = object()
        return e

    def _handler(self, engine, headers=None, payload=b"", command="POST", path="/"):
        h = cs.Handler.__new__(cs.Handler)
        h.engine = engine
        h.headers = headers or {}
        h.rfile = io.BytesIO(payload)
        h.command = command
        h.path = path
        h.wfile = io.BytesIO()
        h.responses = []
        h.close_connection = False

        def _send(code, body, ctype):
            h.responses.append(("send", code, body, ctype))

        def _text(code, s):
            h.responses.append(("text", code, s.encode("utf-8", "replace"),
                               "text/plain; charset=utf-8"))

        def _close_after():
            h.close_connection = True

        h._send = _send
        h._text = _text
        h._close_after = _close_after
        return h

    # ---- /set_ref -------------------------------------------------

    def test_set_ref_success_caches_book(self):
        stub = _StubCd()
        e = self._engine(stub)
        payload = _png((10, 200, 200))
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._set_ref(h, e, {"book": ["bk"]})
        self.assertEqual(h.responses[0][1], 200)
        self.assertTrue(e.has_ref("bk"))

    def test_set_ref_missing_book_400(self):
        stub = _StubCd()
        e = self._engine(stub)
        h = self._handler(e, {"Content-Length": "0"}, b"")
        cs.Handler._set_ref(h, e, {})
        self.assertEqual(h.responses[0][1], 400)
        self.assertTrue(h.close_connection)

    def test_set_ref_missing_book_drains_body_before_response(self):
        # 缺 book 参数同样在 _body() 之前回包：先排空 body，避免 RST 冲掉 400 响应。
        stub = _StubCd()
        e = self._engine(stub)
        payload = b"y" * 3000
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._set_ref(h, e, {})
        self.assertEqual(h.responses[0][1], 400)
        self.assertTrue(h.close_connection)
        self.assertEqual(h.rfile.tell(), len(payload))

    def test_post_unknown_path_drains_body_before_404(self):
        # 未知 POST 路径在路由前就回 404：同样先排空 body，避免 RST 冲掉 404 响应。
        stub = _StubCd()
        e = self._engine(stub)
        payload = b"z" * 2000
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload,
                           command="POST", path="/nope")
        cs.Handler.do_POST(h)
        self.assertEqual(h.responses[0][1], 404)
        self.assertTrue(h.close_connection)
        self.assertEqual(h.rfile.tell(), len(payload))

    def test_set_ref_bad_image_400(self):
        stub = _StubCd()
        e = self._engine(stub)
        payload = b"not-an-image"
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._set_ref(h, e, {"book": ["bk"]})
        self.assertEqual(h.responses[0][1], 400)

    def test_set_ref_load_error_503(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.load_error = "显存不足"
        h = self._handler(e, {"Content-Length": "0"}, b"")
        cs.Handler._set_ref(h, e, {"book": ["bk"]})
        self.assertEqual(h.responses[0][1], 503)

    def test_set_ref_oversize_413_not_cached(self):
        stub = _StubCd()
        e = self._engine(stub)
        payload = _oversize_png()
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._set_ref(h, e, {"book": ["bk"]})
        self.assertEqual(h.responses[0][1], 413)
        self.assertIn("像素", h.responses[0][2].decode("utf-8"))
        self.assertTrue(h.close_connection)
        # 超限参考页不进 LRU 缓存
        self.assertFalse(e.has_ref("bk"))
        self.assertEqual(len(e.refs), 0)

    # ---- /status --------------------------------------------------

    def test_status_lists_sorted_books(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.set_ref("z", _png())
        e.set_ref("a", _png())
        h = self._handler(e, command="GET", path="/status")
        cs.Handler.do_GET(h)
        _, code, body, ctype = h.responses[0]
        self.assertEqual(code, 200)
        self.assertIn("application/json", ctype)
        obj = json.loads(body.decode("utf-8"))
        self.assertEqual(obj["books"], ["a", "z"])
        self.assertTrue(obj["ok"])
        self.assertIsNotNone(obj["model_loaded"])

    def test_status_unknown_path_404(self):
        stub = _StubCd()
        e = self._engine(stub)
        h = self._handler(e, command="GET", path="/nope")
        cs.Handler.do_GET(h)
        self.assertEqual(h.responses[0][1], 404)

    # ---- load_error → /colorize 503 -------------------------------

    def test_colorize_load_error_503(self):
        stub = _StubCd()
        e = self._engine(stub)
        e.load_error = "权重缺失"
        payload = _png((128, 128, 128), (8, 8))
        h = self._handler(e, {"Content-Length": str(len(payload))}, payload)
        cs.Handler._colorize(h, e, {"book": ["bk"]})
        self.assertEqual(h.responses[0][1], 503)

    # ---- 连接响应头 -----------------------------------------------

    def test_send_advertises_close_on_close_after(self):
        h = cs.Handler.__new__(cs.Handler)
        h.command = "POST"
        h.close_connection = True
        h.wfile = io.BytesIO()
        headers: list[tuple[str, str]] = []
        h.send_response = lambda code: None
        h.send_header = lambda k, v: headers.append((k, v))
        h.end_headers = lambda: None
        h._send(200, b"x", "image/png")
        self.assertIn(("Connection", "close"), headers)

    def test_send_keep_alive_has_no_close_header(self):
        h = cs.Handler.__new__(cs.Handler)
        h.command = "POST"
        h.close_connection = False
        h.wfile = io.BytesIO()
        headers: list[tuple[str, str]] = []
        h.send_response = lambda code: None
        h.send_header = lambda k, v: headers.append((k, v))
        h.end_headers = lambda: None
        h._send(200, b"x", "image/png")
        self.assertFalse(any(k == "Connection" for k, _ in headers))

    def test_fix_stdio_sets_replace_errors(self):
        # 保存原 encoding/errors，断言后在 finally 还原，别把进程级 stdio 永久改成 replace。
        saved = [(s.encoding, s.errors) for s in (sys.stdout, sys.stderr)]
        try:
            cs._fix_stdio()
            self.assertEqual(sys.stdout.errors, "replace")
            self.assertEqual(sys.stderr.errors, "replace")
        finally:
            for s, (enc, err) in zip((sys.stdout, sys.stderr), saved):
                try:
                    s.reconfigure(encoding=enc, errors=err)  # type: ignore[attr-defined]
                except Exception:  # noqa: BLE001
                    pass


class ServerSocketTimeoutTest(unittest.TestCase):
    """真实起一个本地临时端口的小 server：验证挂起客户端会被读超时关掉、端口仍可用。"""

    class _TimeoutHandler(cs.Handler):
        timeout = 0.3  # 测试用短超时；生产值见 cs.Handler.timeout

        def handle_error(self, request, client_address):  # 静默基类默认的 traceback 打印
            pass

    def _start_server(self) -> ThreadingHTTPServer:
        engine = cs.ColorizeEngine(None, None, None, None)
        self._TimeoutHandler.engine = engine
        srv = ThreadingHTTPServer(("127.0.0.1", 0), self._TimeoutHandler)
        srv.daemon_threads = True
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        return srv

    def test_idle_client_connection_is_closed_on_timeout(self):
        srv = self._start_server()
        try:
            # 只发请求头 + Content-Length，不发 body：模拟半开/挂起客户端。
            sock = socket.create_connection(srv.server_address, timeout=2)
            try:
                sock.sendall(b"POST /colorize?book=bk HTTP/1.1\r\nContent-Length: 100\r\n\r\n")
                sock.settimeout(2.0)
                start = time.time()
                while sock.recv(4096):
                    pass
                elapsed = time.time() - start
                self.assertLess(elapsed, 1.0, f"挂起连接应在 ~0.3s 被关，实际 {elapsed:.2f}s")
            finally:
                sock.close()

            # 超时关掉一条连接后，同一端口仍能接受正常请求：GET /status 回 200。
            sock2 = socket.create_connection(srv.server_address, timeout=2)
            try:
                sock2.sendall(b"GET /status HTTP/1.1\r\nConnection: close\r\n\r\n")
                resp = sock2.recv(4096)
                self.assertTrue(resp.startswith(b"HTTP/1.1 200"), resp[:80])
            finally:
                sock2.close()
        finally:
            srv.shutdown()
            srv.server_close()


class ServerBusyAdmissionTest(unittest.TestCase):
    """推理准入：名额满 / 等锁超时都回 503 且不进推理；正常路径 200、名额释放后可再进。"""

    class _Handler(cs.Handler):
        pass

    class _Server(ThreadingHTTPServer):
        # handle_error 是服务端方法（不是 Handler）：默认会把连接复位当 traceback 打出来。
        daemon_threads = True

        def handle_error(self, request, client_address):
            pass

    def setUp(self):
        # 与 StubEngineTest 同口径：桩 panel_split 注册进 sys.modules，供服务端线程 import。
        self._old_panel = sys.modules.get("panel_split")
        sys.modules["panel_split"] = _StubPanelSplit

    def tearDown(self):
        if self._old_panel is None:
            sys.modules.pop("panel_split", None)
        else:
            sys.modules["panel_split"] = self._old_panel

    def _start(self, stub: _StubCd):
        engine = cs.ColorizeEngine(None, None, None, None)
        engine.mod = stub
        engine.model = object()
        self._Handler.engine = engine
        srv = self._Server(("127.0.0.1", 0), self._Handler)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        return engine, srv

    def _post(self, srv, book: str = "bk") -> bytes:
        # 灰度页：别走到 204（已彩色）分支，才能真正进推理准入。
        payload = _png((128, 128, 128), (8, 8))
        sock = socket.create_connection(srv.server_address, timeout=3)
        try:
            sock.sendall(
                f"POST /colorize?book={book} HTTP/1.1\r\n"
                f"Content-Length: {len(payload)}\r\n\r\n".encode() + payload
            )
            sock.settimeout(3)
            return sock.recv(4096)
        finally:
            sock.close()

    @staticmethod
    def _status(resp: bytes) -> str:
        return resp.split(b"\r\n", 1)[0].decode("utf-8", "replace")

    def test_inflight_full_rejects_without_inference(self):
        stub = _StubCd()
        engine, srv = self._start(stub)
        try:
            engine.set_ref("bk", _png())
            # 压到 1 个名额并占住（模拟正在推理的请求）：新请求不应再排队。
            engine.slots = threading.BoundedSemaphore(1)
            self.assertTrue(engine.slots.acquire(blocking=False))
            try:
                resp = self._post(srv)
                self.assertIn(" 503", self._status(resp))
                self.assertEqual(stub.calls, [])
            finally:
                engine.slots.release()
        finally:
            srv.shutdown()
            srv.server_close()

    def test_lock_wait_timeout_rejects_without_inference(self):
        stub = _StubCd()
        engine, srv = self._start(stub)
        engine.LOCK_WAIT_TIMEOUT = 0.2
        try:
            engine.set_ref("bk", _png())
            self.assertTrue(engine.lock.acquire(blocking=False))
            try:
                resp = self._post(srv)
                self.assertIn(" 503", self._status(resp))
                self.assertEqual(stub.calls, [])
            finally:
                engine.lock.release()
        finally:
            srv.shutdown()
            srv.server_close()

    def test_normal_path_succeeds_and_releases_slot(self):
        stub = _StubCd()
        engine, srv = self._start(stub)
        try:
            engine.set_ref("bk", _png())
            r1 = self._post(srv)
            self.assertIn(" 200", self._status(r1))
            self.assertEqual(len(stub.calls), 1)
            # 名额已释放：下一请求照样能进推理。
            r2 = self._post(srv)
            self.assertIn(" 200", self._status(r2))
            self.assertEqual(len(stub.calls), 2)
        finally:
            srv.shutdown()
            srv.server_close()


if __name__ == "__main__":
    unittest.main()
