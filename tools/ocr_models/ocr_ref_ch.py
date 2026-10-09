"""日漫 OCR 参考实现 v2（Python）：检测 → 合并 → 按阅读顺序 → 识别。

要点（都是踩过的坑，供 Kotlin 移植照抄）：
- det 输入归一化 mean=[0.485,0.456,0.406] std=[0.229,0.224,0.225]，边长取 32 的倍数；
- det 输出是概率图，阈值 0.3；PP-OCR 的 det 是"文档"检测器，漫画气泡会被切成很多碎片，
  所以必须**合并**（同列/同行且间距小的框并起来）；
- rec 输入 [N,3,48,W]，归一化 (x/255-0.5)/0.5；输出 [N,T,C]；
- CTC 解码：**index 0 = blank，最后一位 = 空格**（PaddleOCR use_space_char 约定），
  中间按 dict.txt 顺序；去重相邻同字符、去 blank；
- 竖排：高 > 宽×1.2 时把裁剪图顺时针转 90° 再识别。

用法: python ocr_ref2.py <图片...>
"""
import sys
import pathlib
import numpy as np
import onnxruntime as ort
from PIL import Image

ort.set_default_logger_severity(3)   # 关掉 ONNX 的形状告警

HERE = pathlib.Path(__file__).parent
DET = HERE / "det.onnx"
REC = HERE / "rec_ch.onnx"
DICT = HERE / "ch_dict.txt"


def load_chars() -> list[str]:
    lines = [l for l in DICT.read_text(encoding="utf-8").split("\n") if l != ""]
    # PaddleOCR: ['blank'] + dict + [' ']（use_space_char=True）
    return ["<blank>"] + lines + [" "]


def det_map(sess, img: np.ndarray, max_side=1600):
    h, w = img.shape[:2]
    scale = min(1.0, max_side / max(h, w))
    nh = max(32, int(round(h * scale / 32)) * 32)
    nw = max(32, int(round(w * scale / 32)) * 32)
    im = np.array(Image.fromarray(img).resize((nw, nh), Image.BILINEAR), dtype=np.float32)
    mean = np.array([0.485, 0.456, 0.406], dtype=np.float32)
    std = np.array([0.229, 0.224, 0.225], dtype=np.float32)
    x = ((im / 255.0 - mean) / std).transpose(2, 0, 1)[None].astype(np.float32)
    prob = sess.run(None, {sess.get_inputs()[0].name: x})[0][0, 0]
    return prob, w / nw, h / nh


def components(mask, score, min_area=12, box_thresh=0.45):
    """4 邻域连通域 + 外接矩形（够用于气泡/文字块）。"""
    h, w = mask.shape
    seen = np.zeros_like(mask, dtype=bool)
    boxes = []
    ys, xs = np.nonzero(mask)
    for y0, x0 in zip(ys, xs):
        if seen[y0, x0]:
            continue
        stack = [(y0, x0)]
        seen[y0, x0] = True
        minx = maxx = x0
        miny = maxy = y0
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
        if area < min_area or maxx - minx < 2 or maxy - miny < 2:
            continue
        if float(score[miny:maxy + 1, minx:maxx + 1].mean()) < box_thresh:
            continue
        boxes.append([minx, miny, maxx, maxy])
    return boxes


def merge_boxes(boxes, gap_x=30, gap_y=16):
    """把重叠或挨得很近的框并起来（漫画气泡会被 det 切碎，不并就没法读）。"""
    changed = True
    out = [list(b) for b in boxes]
    while changed:
        changed = False
        merged = []
        used = [False] * len(out)
        for i in range(len(out)):
            if used[i]:
                continue
            a = out[i]
            for j in range(i + 1, len(out)):
                if used[j]:
                    continue
                b = out[j]
                # 水平/垂直投影是否重叠（带 gap 容差）
                ox = min(a[2], b[2]) - max(a[0], b[0])
                oy = min(a[3], b[3]) - max(a[1], b[1])
                close_x = ox > -gap_x
                close_y = oy > -gap_y
                # 只要"贴着"（一个方向重叠、另一个方向很近）就并
                if (close_x and close_y) and (ox > 0 or oy > 0):
                    a = [min(a[0], b[0]), min(a[1], b[1]), max(a[2], b[2]), max(a[3], b[3])]
                    used[j] = True
                    changed = True
            used[i] = True
            merged.append(a)
        out = merged
    return out


def rec_text(sess, img, box, chars, rec_h=48, max_w=1200):
    x0, y0, x1, y1 = box
    crop = img[max(0, y0):y1, max(0, x0):x1]
    if crop.size == 0:
        return "", False, 0.0
    vertical = (y1 - y0) > (x1 - x0) * 1.2
    pil = Image.fromarray(crop)
    if vertical:
        pil = pil.rotate(-90, expand=True)   # 竖排 → 顺时针转 90° 变横排
    cw, ch = pil.size
    tw = int(round(rec_h * cw / max(1, ch)))
    tw = max(16, min(max_w, tw))
    pil = pil.resize((tw, rec_h), Image.BILINEAR)
    arr = (np.array(pil, dtype=np.float32) / 255.0 - 0.5) / 0.5
    arr = arr.transpose(2, 0, 1)[None].astype(np.float32)
    if tw > 1200:
        return "(too wide)", vertical, 0.0
    out = sess.run(None, {sess.get_inputs()[0].name: arr})[0][0]   # (T, C)
    idx = out.argmax(axis=1)
    probs = out.max(axis=1)
    res = []
    confs = []
    prev = -1
    for i, k in enumerate(idx):
        if k != 0 and k != prev and k < len(chars):
            res.append(chars[k])
            confs.append(float(probs[i]))
        prev = k
    return "".join(res), vertical, (float(np.mean(confs)) if confs else 0.0)


def main():
    paths = sys.argv[1:]
    if not paths:
        print("用法: python ocr_ref2.py <图片...>")
        return
    chars = load_chars()
    det = ort.InferenceSession(str(DET), providers=["CPUExecutionProvider"])
    rec = ort.InferenceSession(str(REC), providers=["CPUExecutionProvider"])
    print(f"字典类别数: {len(chars)}")

    for p in paths:
        img = np.array(Image.open(p).convert("RGB"))
        print(f"\n=== {pathlib.Path(p).name}  {img.shape[1]}x{img.shape[0]} ===")
        prob, sx, sy = det_map(det, img)
        raw = components((prob > 0.3).astype(np.uint8), prob)
        merged = merge_boxes(raw)
        # 还原到原图坐标并按阅读顺序（右→左，上→下）排序
        boxes = [[int(b[0] * sx), int(b[1] * sy), int(b[2] * sx), int(b[3] * sy)] for b in merged]
        boxes = [b for b in boxes if (b[2] - b[0]) > 8 and (b[3] - b[1]) > 8]
        boxes.sort(key=lambda b: (b[1] // 80, -b[0]))
        print(f"  碎片 {len(raw)} → 合并后 {len(boxes)} 个文本框")
        for b in boxes:
            text, vertical, conf = rec_text(rec, img, b, chars)
            if not text.strip():
                continue
            tag = "竖" if vertical else "横"
            print(f"  [{tag}] ({b[0]:4d},{b[1]:4d})-({b[2]:4d},{b[3]:4d}) 置信{conf:.2f}  {text}")


if __name__ == "__main__":
    main()
