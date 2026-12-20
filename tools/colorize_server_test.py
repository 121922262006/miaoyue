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
import sys
import threading
import unittest
from pathlib import Path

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
        self.assertEqual(sorted(e.ref_bytes), ["b", "c"])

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


if __name__ == "__main__":
    unittest.main()
