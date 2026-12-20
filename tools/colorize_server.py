#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""喵阅 · 服务端上色（PC 端，默认 :8765）。

    python tools/colorize_server.py --port 8765

## 接口（与 app 端 `ServerColorizeBackend` 的契约严格对应，不要单方面改）

    GET  /status                       → {"ok":true,"model_loaded":...,"books":[...]}
    POST /set_ref?book=KEY             body = 彩页 PNG bytes → 200 / 400 / 413 / 503
    POST /colorize?book=KEY&res=576&ensemble=1
                                       body = 原页 PNG bytes → 200 PNG / 428 / 204 / 400 / 413 / 503

`/colorize` 的 428/204/400 是**控制流**不是错误：
  - 428 = 这本书还没上传参考页 → app 会自动上传彩页后重试一次
  - 204 = 这页本身是彩页 → app 原样保留
  - 400 = body 不是有效图片（编码问题，重试无意义）
  - 413 = 解码后像素超 8MP（页面过大，不是编码问题）
  - 503 = 服务端起不来（显存不足/权重缺失）→ body 是给用户的自救提示

## 推理管线（复用个人版 comic_reader/tools/，不复制模型代码）

模型 = ColorizeDiffusion（1.7GB fp16 + CLIP 条件模型），跑在 PC 的 CUDA 上。
管线三层（见 `cd_colorize.py` 的 docstring）：CD 出色度 → keep-luma 贴回 → p75 彩度增益。
另外逐格上色（`panel_split.find_panels`）—— 整页喂 CD 会重画分格、出现蓝脸。

依赖的个人版脚本（通过 `CD_TOOLS` 指定，默认 `C:/Users/17003/.zcode/workspace/default/comic_reader/tools`）：
  cd_colorize.py  eval_colorize.py  eval_hybrid.py  panel_split.py

## 为什么模型是懒加载

`GET /status` 是 app 设置页「测试连接」和启动探活用的，如果它触发 1.7GB 权重
加载，用户会以为服务端挂了（首载 90~100s）。所以启动时只解析参数、等第一个
`/colorize` 真正要推理时才加载；`/status` 如实报 `model_loaded: false`。

## 质量档 res / ensemble（与 app 端 Quality 枚举一致）

  res: 448 / 512 / 576（576 是 8GB 卡甜点；640 会溢出到共享内存 68s/页，别加）
  ensemble: 1 或 8（同页跑 N 个 seed，对 raw 输出取平均后再走后处理 —— 顺序不能反）
  steps 固定 8（实测步数无效：8/16/32 步 ΔE 17.42/17.64/17.42）

  res 是**真的作用到推理**：cd_colorize 的 EVAL_SIZE 是模块级全局量，见
  `_colorize_panels_at`（只改 EVAL_SIZE 不改 unletterbox 会让 letterbox 几何错位）。
  参考页按书存一份（与 res 无关），改质量档不需要 app 重传彩页。缓存是
  LRU：按书只留最近 `MAX_REF_BOOKS` 本，超出逐出最久未用的那本（逐出不影响
  正在处理的请求 —— 它手里持有的是局部数组引用，引用计数还在）。

  推理串行：单卡并发会 OOM，`ColorizeEngine.lock` 包住整段扩散循环。

## 依赖 / 启动

跑在 colorize 的 venv 上（torch 2.8+cu128 / numpy / PIL）：
    <venv>/Scripts/python.exe tools/colorize_server.py --port 8765
模型权重与 ColorizeDiffusion 仓库路径见 `--cd-root` / `--ckpt`（默认同个人版）。
"""
from __future__ import annotations

import argparse
import io
import json
import os
import sys
import threading
import time
from collections import OrderedDict
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

import numpy as np
from PIL import Image

# ---------------------------------------------------------------- 配置

HERE = Path(__file__).resolve().parent
DEFAULT_CD_TOOLS = Path(
    os.environ.get("CD_TOOLS", "C:/Users/17003/.zcode/workspace/default/comic_reader/tools")
)
DEFAULT_CD_ROOT = Path(
    os.environ.get("CD_ROOT", "C:/Users/17003/.zcode/workspace/default/colorize_cd")
)
STEPS = 8                       # 步数无效（实测 ΔE 平的），固定 8 最快
CFG_SCALE = 5.0
VALID_RES = (448, 512, 576)     # 与 app Quality 枚举逐值一致
MAX_ENSEMBLE = 8
MAX_REF_BOOKS = 2               # 参考页 LRU：按书只留最近 2 本，防缓存一直涨内存
STYLE_GRAY = 245                # 近白像素阈值（paper_bias 用）
MIN_PAPER_PX = 2000
# 单请求 body 上限：源页 ≤ 8MP 线稿 PNG 通常几 MB，64MB 留足余量；
# 挡畸形 Content-Length / 超大上传把进程内存打满。
MAX_BODY_BYTES = 64 * 1024 * 1024
# 解码后像素上限：与 app 端 MAX_SOURCE_PIXELS 同口径。body 已限 64MB，但一张
# 高压缩比 PNG 解出来可能是几十 MP，叠加推理画布/中间张量会把 PC 内存顶爆 ——
# 合法客户端在端侧已先缩到 8MP 以内，这里只兜底畸形/直连请求。
MAX_SOURCE_PIXELS = 8_000_000

# 在途 + 排队总名额上限：ThreadingHTTPServer 一线程一连接，推理本就串行；超出名额的
# 请求不排队、立刻 503，避免客户端干等到 socket 超时，也避免请求取消/超时后轮到自己
# 还白跑一遍 GPU。留 1 个排队槽只为抹平瞬时抖动，不堆长队。
MAX_INFLIGHT = 2
# 拿到排队名额后等推理锁的最长时间（秒）：拿不到说明前面有长推理，别无限堆线程排队。
# 超时即放弃这次推理、释放名额，回 503，绝不进入 e.colorize。
LOCK_WAIT_TIMEOUT = 30.0


def _fix_stdio() -> None:
    """把 stdout/stderr 固定成 UTF-8、errors=replace。

    服务端日志常被重定向到文件（见自建指南）；Windows 下重定向到文件时 Python 会回落
    到系统 ANSI 代码页（本机 GBK），请求路径里某条日志一旦含 GBK 外字符（少见汉字、
    emoji、非 ASCII 书号）就抛 UnicodeEncodeError，异常一路上抛变成 500。重配成
    UTF-8 + replace 后，写不进去的字符只被替换成占位符，绝不会把正在处理的请求打崩。
    """
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8", errors="replace")  # type: ignore[attr-defined]
        except Exception:  # noqa: BLE001  个别被包装的流上不可用，能跑就行
            pass


# ---------------------------------------------------------------- 引擎


class RefMissingError(Exception):
    """这本书的参考页已被 LRU 逐出（或从未上传）→ 走 428 控制流，不是 503。"""


class SourceTooLargeError(ValueError):
    """解码后像素超上限 → 413（与「body 不是有效图片」的 400 区分开）。"""


class ServerBusyError(Exception):
    """在途/排队名额已满，或等推理锁超时 → 503（服务忙，请稍后再试），不是模型起不来。"""


class ColorizeEngine:
    """模型单例 + 按书缓存的参考页（与 res 无关，一份彩页四档质量共用）。"""

    # 准入上限 / 等锁超时（模块常量为默认值，测试可在实例上覆盖）。
    MAX_INFLIGHT = MAX_INFLIGHT
    LOCK_WAIT_TIMEOUT = LOCK_WAIT_TIMEOUT

    def __init__(self, cd_tools: Path, cd_root: Path, ckpt: Path, device: str | None):
        self.cd_tools = cd_tools
        self.cd_root = cd_root
        self.ckpt = ckpt
        self.device = device
        self.model = None
        self.lock = threading.Lock()          # 串行推理：单卡并发会 OOM
        # 在途 + 排队总名额：满额的新请求不排队、直接 503，避免线程无上限堆积。
        self.slots = threading.BoundedSemaphore(self.MAX_INFLIGHT)
        # 参考页读写都走这把小锁（与推理锁分开：传参考页不必排在扩散循环后面）。
        self.ref_lock = threading.RLock()
        # key = book → ref RGB np.ndarray。彩页原图与推理分辨率无关（res 只决定
        # 这次推理把控制图缩到多大），所以一份就够四档质量共用 —— 改档位不需要
        # app 再上传一遍彩页。OrderedDict 顺便当 LRU 序：最近访问的排到末尾。
        self.refs: OrderedDict[str, np.ndarray] = OrderedDict()
        self.mod = None                       # 动态 import 的 cd_colorize
        self.load_error: str | None = None

    # ---- 懒加载 --------------------------------------------------
    def ensure_model(self) -> None:
        if self.model is not None or self.load_error is not None:
            return
        with self.lock:
            if self.model is not None or self.load_error is not None:
                return
            t0 = time.time()
            try:
                # 个人版脚本用 sys.path 找同目录的 eval_colorize / panel_split，
                # 且 cd_colorize.build_model 会 chdir 到 CD 仓库（configs/ 相对路径）
                p = str(self.cd_tools)
                if p not in sys.path:
                    sys.path.insert(0, p)
                import cd_colorize as cd
                self.mod = cd

                # 权重/配置路径：cd_colorize 自身的默认值来自环境变量 CD_ROOT，
                # 这里显式传参，避免 --cd-root 与进程环境不一致
                free = cd.check_vram(need_gib=2.5, warn_only=False)
                _ = free
                self.model = cd.build_model(str(self.cd_root), str(self.ckpt))
                print(f"[color] 模型就绪 {time.time() - t0:.1f}s", flush=True)
            except SystemExit as e:
                # 显存不足时 cd_colorize 用 SystemExit(msg) 抛出 —— 转成 503 的自救提示
                self.load_error = "显存不足：%s" % e
                print(f"[color] 加载失败：{self.load_error}", flush=True)
            except Exception as e:                       # noqa: BLE001
                self.load_error = f"{type(e).__name__}: {e}"
                print(f"[color] 加载失败：{self.load_error}", flush=True)

    # ---- 参考页 --------------------------------------------------
    def set_ref(self, book: str, data: bytes) -> None:
        # 不在这里 ensure_model()：上传彩页只是解一份像素数组存着，秒回即可。
        # 冷启动 90s 推迟到第一个 /colorize 真正推理时，用户感知更连贯
        # （428 → 上传 → 第一次上色才等一次，而不是上传就卡住）。
        im = _decode(data)                    # 解一次：校验 + 取像素同一份
        if not _within_source_pixels(im):
            # 与 /colorize 页面路径同口径：高压缩比 PNG 解出几十 MP 时，uint8 数组
            # 按 H×W×3 常驻两个 LRU 槽位，先挡在入缓存之前。
            raise SourceTooLargeError("页面过大（超过 %d 像素）" % MAX_SOURCE_PIXELS)
        with self.ref_lock:
            self.refs[book] = np.asarray(im, np.uint8)
            self.refs.move_to_end(book)
            self._evict_refs()
        print(f"[color] set_ref book={book[:12]} {im.size}", flush=True)

    def _evict_refs(self) -> None:
        """超出 `MAX_REF_BOOKS` 逐出最久未用的参考页（调用方必须持有 `ref_lock`）。

        正在处理的请求拿到的是局部数组引用，逐出 dict 里的条目不会把它毁掉
        —— 引用计数还在，数组照样存活到这次推理结束。
        """
        while len(self.refs) > MAX_REF_BOOKS:
            old = next(iter(self.refs))
            self.refs.pop(old, None)

    def has_ref(self, book: str) -> bool:
        with self.ref_lock:
            if book not in self.refs:
                return False
            self.refs.move_to_end(book)        # 访问也算最近在用，别把热书挤掉
            return True

    def get_ref(self, book: str) -> np.ndarray | None:
        """取这本书的参考页（局部引用）；没有则返回 None（→ 428 控制流）。"""
        with self.ref_lock:
            if book not in self.refs:
                return None
            self.refs.move_to_end(book)
            return self.refs[book]

    # ---- 上色 ----------------------------------------------------
    def colorize(self, book: str, res: int, ensemble: int, page: Image.Image) -> bytes:
        """page: 已经解好的原页 RGB 图像（调用方解一次，别在这里重复解码）。"""
        self.ensure_model()
        cd = self.mod
        page_rgb = np.asarray(page, np.uint8)
        ref = self.get_ref(book)
        if ref is None:
            # 参考页被 LRU 逐出（或从未上传）：428 控制流，app 会重传后重试一次。
            raise RefMissingError(book)
        h, w = page_rgb.shape[:2]

        # 逐格：整页喂 CD 会重画分格、换五官、连台词重编（取色度时错位 → 蓝脸）
        from panel_split import find_panels
        boxes = find_panels(page_rgb)
        if not boxes:
            boxes = [(0, 0, w, h)]

        # ensemble：多 seed 对 raw CD 画布取平均，再走后处理（顺序不能反：
        # finalize 里有 p75 增益等非线性，先平均会抵消掉随机误差而非信息）
        # 锁包住整个推理循环：单卡并发会 OOM（注释说的串行就是这里）。
        # 累加用 float32：单通道累加 ≤ 8×255=2040，float32 的 24 位尾数对整数
        # 到 2^24 都精确，精度足够；float64 在 8MP 页上是 192MB，翻倍的内存尖峰。
        canvas = np.zeros((h, w, 3), np.float32)

        # 准入：先占「在途+排队」名额；满额直接放弃，不把线程堆进排队队列。
        if not self.slots.acquire(blocking=False):
            raise ServerBusyError("服务忙：已有请求在排队，请稍后再试")
        try:
            # 拿名额后再等推理锁；超时放弃这次推理，名额由外层 finally 统一释放，
            # 绝不进入推理循环。锁没拿到就不能释放锁。
            if not self.lock.acquire(timeout=self.LOCK_WAIT_TIMEOUT):
                raise ServerBusyError("服务忙：等待超时，请稍后再试")
            try:
                for seed in range(ensemble):
                    one, _ = _colorize_panels_at(
                        cd, self.model, page_rgb, ref, boxes, res,
                        steps=STEPS, gs=CFG_SCALE, seed=seed,
                    )
                    canvas += one.astype(np.float32)
            finally:
                self.lock.release()
        finally:
            self.slots.release()
        cd_page = np.clip(canvas / ensemble, 0, 255).astype(np.uint8)

        out, note = cd.finalize(page_rgb, cd_page, ref, gain=True, fix_paper=True)
        print(f"[color] colorize book={book[:12]} res={res} ens={ensemble} "
              f"{w}x{h} 格={len(boxes)} {note}", flush=True)
        buf = io.BytesIO()
        Image.fromarray(out).save(buf, format="PNG")
        return buf.getvalue()


def _colorize_panels_at(cd, model, page_rgb, ref, boxes, res, steps, gs, seed):
    """按指定推理分辨率 `res` 逐格上色（等价于 cd.colorize_panels，但 res 真生效）。

    为什么不能直接调 cd.colorize_panels：`cd_colorize` 的 EVAL_SIZE 是模块级
    全局量、`content_box` 的默认参数在 def 时就绑定成了 512 —— 只改 EVAL_SIZE
    不改 `unletterbox` 的话，letterbox 还原的几何会按 512 算，整格错位。
    这里在锁内临时把 EVAL_SIZE / LATENT / unletterbox 一起换掉，退出时还原。
    """
    prev_size = cd.EVAL_SIZE
    prev_latent = cd.LATENT
    prev_unletter = cd.unletterbox
    if res != prev_size:
        def unletterbox_at(cd_out, w, h, _size=res):
            x, y, cw, ch = cd.content_box(w, h, _size)
            crop = Image.fromarray(cd_out).crop((x, y, x + cw, y + ch))
            return np.asarray(crop.resize((w, h), Image.BICUBIC), np.uint8)
        cd.EVAL_SIZE = res
        cd.LATENT = res // 8
        cd.unletterbox = unletterbox_at
    try:
        return cd.colorize_panels(
            model, page_rgb, ref, boxes, steps=steps, gs=gs, seed=seed, verbose=False,
        )
    finally:
        cd.EVAL_SIZE = prev_size
        cd.LATENT = prev_latent
        cd.unletterbox = prev_unletter


# ---------------------------------------------------------------- HTTP


def _decode(data: bytes) -> Image.Image:
    """严格解一张图：解不出抛 ValueError（→ 400）。"""
    try:
        im = Image.open(io.BytesIO(data))
        im.load()
        return im.convert("RGB")
    except Exception as e:                                # noqa: BLE001
        raise ValueError("不是有效图片：%s" % e) from e


def _within_source_pixels(im: Image.Image) -> bool:
    """解码后像素数是否在 [MAX_SOURCE_PIXELS] 以内（与 app 端同口径）。"""
    return im.width * im.height <= MAX_SOURCE_PIXELS


def _is_colored(im: Image.Image) -> bool:
    """彩页判定：与 cd_colorize.is_color_page 同口径（服务端返回 204 用）。

    im 是已解好的 RGB 图（调用方解一次，彩页判定与上色共用同一份像素）。
    """
    a = np.asarray(im.resize((160, 226)), np.float64)
    cb = (-0.168736 * a[..., 0] - 0.331264 * a[..., 1] + 0.5 * a[..., 2]) / 255.0
    cr = (0.5 * a[..., 0] - 0.418688 * a[..., 1] - 0.081312 * a[..., 2]) / 255.0
    return float((np.hypot(cb, cr) >= 0.10).mean()) > 0.08


def _content_length(raw: str | None) -> int:
    """解析 Content-Length：缺失 = 0；非法整数 / 负数 / 超上限抛 ValueError（→ 400）。"""
    if raw is None or raw == "":
        return 0
    try:
        n = int(raw)
    except ValueError:
        raise ValueError("Content-Length 不是合法整数")
    if n < 0:
        raise ValueError("Content-Length 为负数")
    if n > MAX_BODY_BYTES:
        raise ValueError("请求体超过 %d MB 上限" % (MAX_BODY_BYTES // (1024 * 1024)))
    return n


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    engine: ColorizeEngine

    # 每连接 socket 读写超时（秒）。ThreadingHTTPServer 一线程一连接，半开/挂起的
    # 客户端若永久占住读，线程会泄漏；这里给单次 socket 读写操作设上限。注意它约束的
    # 是每次 read/write 系统调用本身，不是两次 IO 之间的推理耗时 —— 冷加载 / 长推理
    # 期间并没有阻塞在 socket 读上，不会被这个超时打断。读超时由基类
    # handle_one_request 收尾关连接，不会把半截请求留给下一条连接。
    timeout = 30.0

    def log_message(self, fmt, *args):                     # 默认日志太吵
        pass

    def _close_after(self) -> None:
        """没消费请求体就提前回包（404 / 400 / 428 / 503）时调用：
        HTTP/1.1 长连接下残留的 body 字节会冲乱下一个请求的头解析，直接关连接最稳。"""
        self.close_connection = True

    def _drain_body(self) -> None:
        """回包前把 Content-Length 指定的请求体读完丢弃。

        根因：HTTP/1.1 下若 body 还没读完就响应并关连接，内核会给对端发 RST，
        把正在写/刚收的响应一起冲掉 —— 客户端表现为 `Connection reset`（而不是
        本该返回的 428/400/503）。下面这些分支在 `_body()` 之前就提前回包，
        必须先把残留字节排空，再 `_close_after()` + 回包。

        Content-Length 非法 / 超限时直接不读（留给后续 `_body()` 抛 400）；
        read 返回空（客户端已断）也提前退出。
        """
        try:
            remaining = _content_length(self.headers.get("Content-Length"))
        except ValueError:
            return
        while remaining > 0:
            chunk = self.rfile.read(min(65536, remaining))
            if not chunk:
                break
            remaining -= len(chunk)

    # ---- 响应工具 ------------------------------------------------
    def _send(self, code: int, body: bytes, ctype: str) -> None:
        self.send_response(code)
        # 走 _close_after 主动关连接的响应必须显式告知客户端：否则按 HTTP/1.1
        # keep-alive 约定，客户端会复用这条即将被服务端关掉的 socket，下一个请求
        # 直接撞 EOF/RST。
        if self.close_connection:
            self.send_header("Connection", "close")
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json(self, code: int, obj: dict) -> None:
        self._send(code, json.dumps(obj, ensure_ascii=False).encode("utf-8"),
                   "application/json; charset=utf-8")

    def _text(self, code: int, s: str) -> None:
        self._send(code, s.encode("utf-8", "replace"), "text/plain; charset=utf-8")

    def _body(self) -> bytes:
        n = _content_length(self.headers.get("Content-Length"))
        if n == 0:
            return b""
        data = self.rfile.read(n)
        if len(data) != n:
            # 短读（客户端中途断开）：残留半截 body 不能留给下一个请求
            raise ValueError("请求体不完整（短读）")
        return data

    def _params(self) -> tuple[str, dict]:
        u = urlparse(self.path)
        return u.path, parse_qs(u.query)

    # ---- 路由 ----------------------------------------------------
    def do_GET(self):
        path, _ = self._params()
        if path != "/status":
            self._json(404, {"error": "not found"})
            return
        e = self.engine
        with e.ref_lock:
            books = sorted(e.refs)
        self._json(200, {
            "ok": e.load_error is None,
            "model_loaded": e.model is not None,
            "error": e.load_error,
            "books": books,
            "device": "cuda" if e.model is not None else "pending",
        })

    def do_POST(self):
        path, q = self._params()
        e = self.engine
        if path == "/set_ref":
            self._set_ref(e, q)
        elif path == "/colorize":
            self._colorize(e, q)
        else:
            self._drain_body()
            self._close_after()
            self._json(404, {"error": "not found"})

    def _set_ref(self, e: ColorizeEngine, q: dict) -> None:
        book = (q.get("book") or [""])[0]
        if not book:
            self._drain_body()
            self._close_after()
            self._text(400, "缺少 book 参数")
            return
        if e.load_error:
            self._drain_body()
            self._close_after()
            self._text(503, e.load_error)
            return
        try:
            data = self._body()
        except ValueError as ex:
            self._close_after()
            self._text(400, str(ex))
            return
        if not data:
            self._close_after()
            self._text(400, "空请求体")
            return
        try:
            e.set_ref(book, data)
            self._text(200, "ok")
        except SourceTooLargeError as ex:
            self._close_after()
            self._text(413, str(ex))
        except ValueError as ex:
            self._close_after()
            self._text(400, str(ex))
        except Exception as ex:                            # noqa: BLE001
            self._text(503, f"参考页处理失败：{type(ex).__name__}: {ex}")

    def _colorize(self, e: ColorizeEngine, q: dict) -> None:
        book = (q.get("book") or [""])[0]
        if not book:
            self._drain_body()
            self._close_after()
            self._text(400, "缺少 book 参数")
            return
        res = _parse_res(q)
        ensemble = _parse_ensemble(q)
        if e.load_error:
            self._drain_body()
            self._close_after()
            self._text(503, e.load_error)
            return
        if not e.has_ref(book):
            # 428 是控制流：app 收到后会上传彩页再重试一次
            self._drain_body()
            self._close_after()
            self._text(428, "这本书还没上传参考页")
            return
        try:
            data = self._body()
        except ValueError as ex:
            self._close_after()
            self._text(400, str(ex))
            return
        if not data:
            self._close_after()
            self._text(400, "空请求体")
            return
        try:
            page = _decode(data)            # 只解一次：彩页判定与上色共用
        except ValueError as ex:
            self._close_after()
            self._text(400, str(ex))
            return
        if not _within_source_pixels(page):
            self._close_after()
            self._text(413, "页面过大（超过 %d 像素）" % MAX_SOURCE_PIXELS)
            return
        if _is_colored(page):
            # 204 = 本来就是彩页，app 原样保留
            self._send(204, b"", "text/plain")
            return
        try:
            png = e.colorize(book, res, ensemble, page)
            self._send(200, png, "image/png")
        except RefMissingError:
            # 与前面的 has_ref 同口径：参考页被 LRU 挤掉，app 重传后再试一次。
            self._text(428, "这本书还没上传参考页")
        except ServerBusyError as ex:
            # 名额满 / 等锁超时：服务忙，不是模型起不来；body 已读完，直接回 503。
            self._text(503, str(ex))
        except Exception as ex:                            # noqa: BLE001
            import traceback
            traceback.print_exc()
            self._text(503, f"上色失败：{type(ex).__name__}: {ex}")


def _parse_res(q: dict) -> int:
    try:
        v = int((q.get("res") or ["576"])[0])
    except (TypeError, ValueError):
        return 576
    return v if v in VALID_RES else 576


def _parse_ensemble(q: dict) -> int:
    try:
        v = int((q.get("ensemble") or ["1"])[0])
    except (TypeError, ValueError):
        return 1
    return v if 1 <= v <= MAX_ENSEMBLE else 1


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--port", type=int, default=8765)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--cd-tools", type=Path, default=DEFAULT_CD_TOOLS)
    ap.add_argument("--cd-root", type=Path, default=DEFAULT_CD_ROOT)
    ap.add_argument("--ckpt", type=Path, default=None,
                    help="权重路径，默认 <cd-root>/v2-full.safetensors")
    ap.add_argument("--device", default=None, help="cuda / cpu（默认 CUDA 优先）")
    a = ap.parse_args()

    _fix_stdio()
    ckpt = a.ckpt or (a.cd_root / "v2-full.safetensors")
    # 让个人版脚本的默认路径也跟着 --cd-root 走（它内部有 os.environ.get('CD_ROOT')）
    os.environ["CD_ROOT"] = str(a.cd_root)
    Handler.engine = ColorizeEngine(a.cd_tools, a.cd_root, ckpt, a.device)
    srv = ThreadingHTTPServer((a.host, a.port), Handler)
    # 工作线程设为守护线程：单卡推理串行、没有需要在退出后保活的后台任务，
    # 退出进程时不应被一条在途推理拖住。
    srv.daemon_threads = True
    print(f"[color] listening http://{a.host}:{a.port}/status", flush=True)
    print(f"[color] cd_tools={a.cd_tools}", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
