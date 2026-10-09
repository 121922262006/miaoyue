"""OCR 参考实现（Python）：把「检测 → 识别」整条链先跑通，验证质量与数值。

用途：
1. 确认 det/rec 模型的输入输出形状与预处理参数（好照着写 Kotlin）；
2. 拿真实日漫页看识别率，决定这个方案值不值得移植到 App；
3. 作为 Kotlin 实现的**参考数值**来源（同一张图、同一份模型，输出应当接近）。

用法: python ocr_ref.py <图片路径> [更多图片...]
"""
import sys
import pathlib
import numpy as np
import onnxruntime as ort
from PIL import Image

MODELS = pathlib.Path(__file__).parent
DET = MODELS / "det.onnx"
REC = MODELS / "rec_ja.onnx"
DICT = MODELS / "japan_dict.txt"


def load_dict() -> list[str]:
    chars = DICT.read_text(encoding="utf-8").split("\n")
    # PaddleOCR 的 CTC 字典：index 0 是 blank，字符从 1 开始；末尾常带一个空格字符
    return ["<blank>"] + chars


def describe(model_path: pathlib.Path) -> None:
    sess = ort.InferenceSession(str(model_path), providers=["CPUExecutionProvider"])
    print(f"[{model_path.name}]")
    for i in sess.get_inputs():
        print(f"  in : {i.name} {i.shape} {i.type}")
    for o in sess.get_outputs():
        print(f"  out: {o.name} {o.shape} {o.type}")


def det_boxes(sess, img: np.ndarray, thresh=0.3, box_thresh=0.5, max_side=960):
    """DBNet 检测：等比缩放到 max_side，输出概率图 → 二值化 → 连通域 → 外接矩形。"""
    h, w = img.shape[:2]
    scale = min(1.0, max_side / max(h, w))
    nh, nw = max(32, int(round(h * scale / 32) * 32)), max(32, int(round(w * scale / 32) * 32))
    im = np.array(Image.fromarray(img).resize((nw, nh), Image.BILINEAR), dtype=np.float32)
    # PaddleOCR det 标准归一化
    mean = np.array([0.485, 0.456, 0.406], dtype=np.float32)
    std = np.array([0.229, 0.224, 0.225], dtype=np.float32)
    x = (im / 255.0 - mean) / std
    x = x.transpose(2, 0, 1)[None].astype(np.float32)

    name_in = sess.get_inputs()[0].name
    prob = sess.run(None, {name_in: x})[0]
    print(f"  det 输出形状: {prob.shape}")
    m = prob[0, 0]
    # 概率图尺寸与输入同尺寸（PP-OCRv3 det 输出为 1/1）
    mask = (m > thresh).astype(np.uint8)

    boxes = connected_boxes(mask, box_thresh=box_thresh, score=m)
    out = []
    for (x0, y0, x1, y1, score) in boxes:
        # 还原到原图坐标
        sx, sy = w / nw, h / nh
        out.append((int(x0 * sx), int(y0 * sy), int(x1 * sx), int(y1 * sy), score))
    return out


def connected_boxes(mask, box_thresh, score, min_area=8):
    """极简连通域（4 邻域 BFS）+ 外接矩形。够用于气泡这种近似矩形区域。"""
    h, w = mask.shape
    seen = np.zeros_like(mask, dtype=bool)
    boxes = []
    for y in range(h):
        for x in range(w):
            if mask[y, x] == 0 or seen[y, x]:
                continue
            stack = [(y, x)]
            seen[y, x] = True
            minx = maxx = x
            miny = maxy = y
            area = 0
            while stack:
                cy, cx = stack.pop()
                area += 1
                if cx < minx: minx = cx
                if cx > maxx: maxx = cx
                if cy < miny: miny = cy
                if cy > maxy: maxy = cy
                for ny, nx in ((cy - 1, cx), (cy + 1, cx), (cy, cx - 1), (cy, cx + 1)):
                    if 0 <= ny < h and 0 <= nx < w and mask[ny, nx] and not seen[ny, nx]:
                        seen[ny, nx] = True
                        stack.append((ny, nx))
            if area < min_area:
                continue
            if maxx - minx < 3 or maxy - miny < 3:
                continue
            if score is not None and float(score[miny:maxy + 1, minx:maxx + 1].mean()) < box_thresh:
                continue
            boxes.append((minx, miny, maxx, maxy, float(score[miny:maxy + 1, minx:maxx + 1].mean())))
    return boxes


def rec_text(sess, img: np.ndarray, box, chars, rec_h=48, max_w=320):
    x0, y0, x1, y1 = box[:4]
    crop = img[y0:y1, x0:x1]
    if crop.size == 0:
        return "", 0.0
    # 竖排：高明显大于宽时旋转 90°，让模型按横排读
    vertical = (y1 - y0) > (x1 - x0) * 1.2
    pil = Image.fromarray(crop)
    if vertical:
        pil = pil.rotate(-90, expand=True)
    cw, ch = pil.size
    ratio = cw / ch
    tw = int(round(rec_h * ratio))
    tw = max(8, min(max_w, tw))
    pil = pil.resize((tw, rec_h), Image.BILINEAR)
    arr = np.array(pil, dtype=np.float32) / 255.0
    arr = (arr - 0.5) / 0.5
    arr = arr.transpose(2, 0, 1)[None].astype(np.float32)

    name_in = sess.get_inputs()[0].name
    out = sess.run(None, {name_in: arr})[0]     # (1, T, C)
    return ctc_decode(out[0], chars), vertical


def ctc_decode(logits: np.ndarray, chars: list[str]):
    idx = logits.argmax(axis=1)
    probs = logits.max(axis=1)
    out = []
    confs = []
    prev = -1
    for i, k in enumerate(idx):
        if k != 0 and k != prev:
            if k < len(chars):
                out.append(chars[k])
                confs.append(float(probs[i]))
        prev = k
    conf = float(np.mean(confs)) if confs else 0.0
    return "".join(out), conf, len(out)


def main():
    paths = sys.argv[1:]
    if not paths:
        print("用法: python ocr_ref.py <图片...>")
        return
    describe(DET)
    describe(REC)
    chars = load_dict()
    print(f"字典长度: {len(chars)}")

    det = ort.InferenceSession(str(DET), providers=["CPUExecutionProvider"])
    rec = ort.InferenceSession(str(REC), providers=["CPUExecutionProvider"])

    for p in paths:
        img = np.array(Image.open(p).convert("RGB"))
        print(f"\n=== {pathlib.Path(p).name}  {img.shape[1]}x{img.shape[0]} ===")
        boxes = det_boxes(det, img)
        print(f"  检出文本框: {len(boxes)}")
        for b in boxes:
            text, vertical, n = rec_text(rec, img, b, chars)
            tag = "竖" if vertical else "横"
            print(f"  [{tag}] ({b[0]},{b[1]})-({b[2]},{b[3]}) 得分{b[4]:.2f} → {text}")


if __name__ == "__main__":
    main()
