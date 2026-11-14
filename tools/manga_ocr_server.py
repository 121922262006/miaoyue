"""喵阅 · 云端漫画 OCR 服务（PC 端，默认 :8770）。

    python tools/manga_ocr_server.py --port 8770

## 接口（以 app 端 `MangaOcr.cloudOcrOnce` 的解析为准）

    POST /ocr      body = JPEG/PNG 原始字节（Content-Type: application/octet-stream）
    → {"bubbles": [{"text": "…", "rect": [l, t, r, b], "vertical": true}, …]}

    GET  /health   → {"ok": true, "det": …, "rec": …, "device": …}

**坐标是"收到的这张图"的像素坐标**：app 上传前会把页面缩到最长边 1280，
拿回结果后再自己乘 `1/scaleDown` 还原。所以这里绝对不能再按原页尺寸换算。

## 两个模型为什么是这两个

- **检测**：`tools/ocr_models/det.onnx`（PP-OCR det，2.4MB）。在真实漫画页上
  实测 21 框/页，框贴合文字块、不跨气泡 —— 见 `docs` 里的对照图。
- **识别**：`manga-ocr`（Manga109 训练的 VisionEncoderDecoder，漫画特化）。
  竖排、多行、振假名一次过，不用把竖排图转 90°。

  ⚠ 仓库里另有 `tools/ocr_models/rec_ja_v3.onnx`（PaddleOCR 日文识别），
  它是**通用** OCR，读漫画竖排对白明显更差（实测一堆低置信乱码）。
  只作为没有 manga-ocr 时的降级。

  ⚠ `mocr-models/comic-text-detector*.onnx` 虽然是漫画专用检测器，
  但它的三个输出（blk/seg/det）解码约定没有文档，试过 raw / /255 /
  ImageNet 归一化三套预处理，掩膜都不干净（发丝、描边一起点亮），
  `blk` 的 64512 个候选解出来全是退化框。**暂时不用**，留作以后研究。

## 依赖

跑在 colorize 的 venv 上（有 torch 2.8+cu128 / onnxruntime / cv2 / numpy）：

    <venv>/python.exe tools/manga_ocr_server.py --port 8770

`transformers` 装在独立目录（默认 `C:\\Users\\17003\\mocr-py`），脚本会自己
把它塞进 `sys.path`，**不动 venv 本身的依赖**（免得把 colorize 搞坏）。
"""
from __future__ import annotations

import argparse
import io
import json
import os
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

# transformers / fugashi 装在独立目录里，先挂进 sys.path 再 import
_EXTRA = os.environ.get("MOCR_PY") or r"C:\Users\17003\mocr-py"
if os.path.isdir(_EXTRA) and _EXTRA not in sys.path:
    # 2026-11-15：必须前置，不能 append。venv 里若被装了更高版本的
    # tokenizers（实测 0.23.3），append 会让它先于 _EXTRA 的 0.22.2 被导入，
    # transformers 4.57.6 的 require_version(<=0.23.0) 直接抛 ImportError，
    # 服务在「加载模型」阶段就崩。两边 numpy 同为 2.5.4，且 torch/cv2/
    # onnxruntime 只存在于 venv，前置 _EXTRA 不会盖掉它们。
    sys.path.insert(0, _EXTRA)

os.environ.setdefault("TRANSFORMERS_OFFLINE", "1")
os.environ.setdefault("HF_HUB_OFFLINE", "1")

import warnings

import numpy as np
import onnxruntime as ort
from PIL import Image

warnings.filterwarnings("ignore")

HERE = Path(__file__).resolve().parent
DET_MODEL = HERE / "ocr_models" / "det.onnx"

sys.path.insert(0, str(HERE / "ocr_models"))
import ocr_ref2 as ref  # noqa: E402  检测的后处理（连通域 + 合并）直接用参考实现

# ---------------------------------------------------------------- 配置

# 检测框合并阈值。14/10 是"只并碎片"的原始值，会把同一气泡里的每一条竖排
# 单独留成一个框；36/30 在真实漫画页上正好把同一气泡的多行并起来而不跨气泡
# （实测 21 框/页，对照图见 docs）。
GAP_X = 36
GAP_Y = 30
DET_THRESH = 0.3
MIN_BOX = 8          # 小于这个边长的框直接丢
MAX_BOXES = 80       # 异常页面保护
REC_BATCH = 12       # 一次 generate 喂多少块

# 过滤门槛（见 HANDOFF-20261111 §账2）：长度放宽到 2，假名门槛保持 2。
# 前者救「えっ」「うそ」这类短促对白，后者挡的是没有假名的块
# （双语页的中文层、暗部误检）——两条是不同的事，不能一起放。
MIN_LEN = 2
MIN_KANA = 2

HIRA = range(0x3040, 0x30A0)
KATA = range(0x30A0, 0x3100)


def _kana(s: str) -> int:
    return sum(1 for ch in s if ord(ch) in HIRA or ord(ch) in KATA)


# ---------------------------------------------------------------- 模型


class OcrEngine:
    def __init__(self, det_path: Path, rec_dir: str, device: str | None, max_side: int):
        t0 = time.time()
        self.det = ort.InferenceSession(str(det_path), providers=["CPUExecutionProvider"])
        self.max_side = max_side

        import torch
        from transformers import AutoTokenizer, VisionEncoderDecoderModel

        try:
            from transformers import ViTImageProcessor as _FE
        except Exception:                                    # transformers < 4.26
            from transformers import ViTFeatureExtractor as _FE

        self.torch = torch
        self.dev = device or ("cuda" if torch.cuda.is_available() else "cpu")
        self.model = VisionEncoderDecoderModel.from_pretrained(rec_dir).eval().to(self.dev)
        self.fe = _FE.from_pretrained(rec_dir)
        self.tok = AutoTokenizer.from_pretrained(rec_dir)
        print(f"[ocr] 模型就绪 {time.time() - t0:.1f}s  device={self.dev}", flush=True)

    # -- 检测 ------------------------------------------------------
    def detect(self, img: np.ndarray) -> list[list[int]]:
        prob, sx, sy = ref.det_map(self.det, img, max_side=self.max_side)
        raw = ref.components((prob > DET_THRESH).astype(np.uint8), prob)
        merged = ref.merge_boxes(raw, gap_x=GAP_X, gap_y=GAP_Y)
        boxes = [
            [int(b[0] * sx), int(b[1] * sy), int(b[2] * sx), int(b[3] * sy)]
            for b in merged
        ]
        boxes = [b for b in boxes if (b[2] - b[0]) > MIN_BOX and (b[3] - b[1]) > MIN_BOX]
        # 阅读顺序：日漫右→左、上→下
        boxes.sort(key=lambda b: (b[1] // 120, -b[0]))
        return boxes[:MAX_BOXES]

    # -- 识别 ------------------------------------------------------
    def recognize(self, img: np.ndarray, boxes: list[list[int]]) -> list[str]:
        crops = []
        for x0, y0, x1, y1 in boxes:
            crop = img[max(0, y0):y1, max(0, x0):x1]
            if crop.size == 0 or crop.shape[0] < 4 or crop.shape[1] < 4:
                crops.append(None)
            else:
                crops.append(Image.fromarray(crop))
        out = [""] * len(boxes)
        todo = [(i, im) for i, im in enumerate(crops) if im is not None]
        for s in range(0, len(todo), REC_BATCH):
            chunk = todo[s:s + REC_BATCH]
            pv = self.fe(images=[im for _, im in chunk], return_tensors="pt").pixel_values
            with self.torch.no_grad():
                gen = self.model.generate(pv.to(self.dev), max_length=64)
            texts = self.tok.batch_decode(gen, skip_special_tokens=True)
            for (i, _), t in zip(chunk, texts):
                # manga-ocr 是字符级 BERT 解码，输出会在每个字之间插空格
                out[i] = t.replace(" ", "").replace("\u3000", "").strip()
        return out

    # -- 整页 ------------------------------------------------------
    def run(self, data: bytes) -> dict:
        t0 = time.time()
        img = np.array(Image.open(io.BytesIO(data)).convert("RGB"))
        h, w = img.shape[:2]

        # 空白页快速通道（灰度几乎全白且极差很小）
        g = img.mean(axis=2)
        if g.min() >= 200 and (g.max() - g.min()) <= 12:
            return {"bubbles": [], "ms": int((time.time() - t0) * 1000), "note": "blank"}

        boxes = self.detect(img)
        t1 = time.time()
        texts = self.recognize(img, boxes)
        t2 = time.time()

        bubbles = []
        drop_short = drop_kana = 0
        for (x0, y0, x1, y1), t in zip(boxes, texts):
            if len(t) < MIN_LEN:
                drop_short += 1
                continue
            if _kana(t) < MIN_KANA:
                drop_kana += 1
                continue
            bubbles.append({
                "text": t,
                "rect": [int(x0), int(y0), int(x1), int(y1)],
                "vertical": (y1 - y0) > (x1 - x0) * 1.2,
            })

        print(
            f"[ocr] {w}x{h} 检测={t1 - t0:.2f}s 识别={t2 - t1:.2f}s "
            f"块={len(boxes)} 留={len(bubbles)} 丢短={drop_short} 丢无假名={drop_kana}",
            flush=True,
        )
        return {"bubbles": bubbles, "ms": int((time.time() - t0) * 1000)}


ENGINE: OcrEngine | None = None


# ---------------------------------------------------------------- HTTP


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):      # 默认日志太吵，只留我们自己的
        pass

    def _send(self, code: int, payload: dict):
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        # 2026-11-15：App 的 MangaOcr.probeCloudOcr() 用 GET 直接打设置里填的
        # `/ocr` 地址探活（只看 2xx）。重建服务时只留了 /health，导致 GET /ocr
        # 返回 404 → 探活误判「云端不可达」。两个路径都回 200。
        if self.path.startswith("/health") or self.path.startswith("/ocr"):
            assert ENGINE is not None
            self._send(200, {"ok": True, "device": ENGINE.dev, "max_side": ENGINE.max_side})
        else:
            self._send(404, {"error": "not found"})

    def do_POST(self):
        if not self.path.startswith("/ocr"):
            self._send(404, {"error": "not found"})
            return
        try:
            n = int(self.headers.get("Content-Length") or 0)
            data = self.rfile.read(n) if n else b""
            if not data:
                self._send(400, {"error": "empty body"})
                return
            assert ENGINE is not None
            self._send(200, ENGINE.run(data))
        except Exception as e:                       # 任何异常都回 500，让 app 降级
            import traceback
            traceback.print_exc()
            self._send(500, {"error": f"{type(e).__name__}: {e}"})


def main():
    global ENGINE
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=8770)
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--det-model", default=str(DET_MODEL))
    ap.add_argument("--rec-model", default=r"C:\Users\17003\mocr-models\manga-ocr-base")
    ap.add_argument("--device", default=None, help="cuda / cpu，默认自动")
    ap.add_argument("--max-side", type=int, default=1280)
    a = ap.parse_args()

    ENGINE = OcrEngine(Path(a.det_model), a.rec_model, a.device, a.max_side)
    srv = ThreadingHTTPServer((a.host, a.port), Handler)
    print(f"[ocr] listening http://{a.host}:{a.port}/ocr", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
