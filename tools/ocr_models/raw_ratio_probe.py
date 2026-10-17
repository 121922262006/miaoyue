"""生肉占比探针（T2）：检测 → 合并 → 日文识别 → 假名占比判生肉。

目的（见 docs/research/09-超分与翻译-20261016.md §3）：
在真正立项做漫画翻译之前，先低成本量一下"用户手上的书里到底有多少页是生肉（日文原版）"。
判据与 Kotlin 侧 LangGate 完全一致：**假名（平假名/片假名）占有效字符的比例 ≥ 0.15**。

链路复用 ocr_ref2.py 的 det/merge/rec 实现（这些是踩过坑的参考实现），
只把输出换成"每页一个占比 + 汇总"，不打印每个文本框。

用法:
  python raw_ratio_probe.py <图片...>
  python raw_ratio_probe.py --dir <目录>            # 递归扫目录里的 jpg/png/webp
  python raw_ratio_probe.py --cbz <漫画.cbz>        # 依次识别压缩包里的页
"""
import sys
import pathlib
import numpy as np
import onnxruntime as ort
from PIL import Image
import zipfile
import io

ort.set_default_logger_severity(3)

HERE = pathlib.Path(__file__).parent
DET = HERE / "det.onnx"
REC = HERE / "rec_ja_v3.onnx"
DICT = HERE / "japan_v3_dict.txt"

KANA_RATIO_THRESHOLD = 0.15   # 与 LangGate.KANA_RATIO_THRESHOLD 保持一致


def load_chars() -> list[str]:
    lines = [l for l in DICT.read_text(encoding="utf-8").split("\n") if l != ""]
    return ["<blank>"] + lines + [" "]


def is_kana(c: str) -> bool:
    o = ord(c)
    return (0x3041 <= o <= 0x309F) or (0x30A0 <= o <= 0x30FF) or \
        (0x31F0 <= o <= 0x31FF) or (0xFF66 <= o <= 0xFF9D)


def is_meaningful(c: str) -> bool:
    o = ord(c)
    return is_kana(c) or (0x4E00 <= o <= 0x9FFF) or (0x3400 <= o <= 0x4DBF) or c.isalnum()


def kana_ratio(text: str) -> tuple[int, int, float]:
    kana = total = 0
    for c in text:
        if not is_meaningful(c):
            continue
        total += 1
        if is_kana(c):
            kana += 1
    return kana, total, (kana / total if total else 0.0)


# ---------------- 复用 ocr_ref2.py 的实现 ----------------

def det_map(sess, img, max_side=1280):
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


def merge_boxes(boxes, gap_x=14, gap_y=10):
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
                ox = min(a[2], b[2]) - max(a[0], b[0])
                oy = min(a[3], b[3]) - max(a[1], b[1])
                if (ox > -gap_x and oy > -gap_y) and (ox > 0 or oy > 0):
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
        pil = pil.rotate(-90, expand=True)
    cw, ch = pil.size
    tw = int(round(rec_h * cw / max(1, ch)))
    tw = max(16, min(max_w, tw))
    pil = pil.resize((tw, rec_h), Image.BILINEAR)
    arr = (np.array(pil, dtype=np.float32) / 255.0 - 0.5) / 0.5
    arr = arr.transpose(2, 0, 1)[None].astype(np.float32)
    out = sess.run(None, {sess.get_inputs()[0].name: arr})[0][0]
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


def ocr_page(det, rec, img, chars):
    """返回该页识别出的全部文本（按阅读顺序拼接，不一页一页打印框）。"""
    prob, sx, sy = det_map(det, img)
    raw = components((prob > 0.3).astype(np.uint8), prob)
    merged = merge_boxes(raw)
    boxes = [[int(b[0] * sx), int(b[1] * sy), int(b[2] * sx), int(b[3] * sy)] for b in merged]
    boxes = [b for b in boxes if (b[2] - b[0]) > 8 and (b[3] - b[1]) > 8]
    boxes.sort(key=lambda b: (b[1] // 80, -b[0]))
    texts = []
    for b in boxes:
        text, _v, _c = rec_text(rec, img, b, chars)
        if text.strip():
            texts.append(text)
    return "".join(texts), len(boxes)


def iter_images(args):
    for a in args:
        p = pathlib.Path(a)
        if p.is_dir():
            for f in sorted(p.rglob("*")):
                if f.suffix.lower() in (".jpg", ".jpeg", ".png", ".webp", ".bmp"):
                    yield f.name, lambda f=f: np.array(Image.open(f).convert("RGB"))
        else:
            yield p.name, lambda p=p: np.array(Image.open(p).convert("RGB"))


def iter_cbz(path):
    with zipfile.ZipFile(path) as z:
        names = sorted(n for n in z.namelist()
                       if n.lower().endswith((".jpg", ".jpeg", ".png", ".webp", ".bmp")))
        for n in names:
            data = z.read(n)
            yield pathlib.Path(n).name, lambda data=data: np.array(Image.open(io.BytesIO(data)).convert("RGB"))


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    mode = next((a for a in sys.argv[1:] if a.startswith("--")), None)

    chars = load_chars()
    det = ort.InferenceSession(str(DET), providers=["CPUExecutionProvider"])
    rec = ort.InferenceSession(str(REC), providers=["CPUExecutionProvider"])
    print(f"字典类别数: {len(chars)}  阈值: {KANA_RATIO_THRESHOLD}")

    if mode == "--cbz":
        srcs = iter_cbz(args[0])
    elif mode == "--dir":
        srcs = iter_images(args[:1])
    else:
        srcs = iter_images(args)

    rows = []
    for name, loader in srcs:
        try:
            img = loader()
        except Exception as e:
            print(f"  跳过 {name}: {e}")
            continue
        text, nbox = ocr_page(det, rec, img, chars)
        kana, total, ratio = kana_ratio(text)
        raw = ratio >= KANA_RATIO_THRESHOLD
        rows.append((name, nbox, total, kana, ratio, raw))
        print(f"  {'生肉' if raw else '非生肉'}  {name:40s} 框{nbox:3d} 有效字{total:4d} 假名{kana:4d} 占比{ratio:.3f}")

    if not rows:
        print("没有可处理的图片")
        return
    raw_cnt = sum(1 for r in rows if r[5])
    print("\n===== 汇总 =====")
    print(f"总页数 {len(rows)}，判为生肉 {raw_cnt} 页，生肉占比 {raw_cnt / len(rows):.1%}")
    print(f"（判据：假名占比 ≥ {KANA_RATIO_THRESHOLD}，与 LangGate 一致）")
    if raw_cnt / len(rows) < 0.10:
        print("结论：生肉占比 < 10% → 按 09 文档 §3 的建议，翻译功能**暂不立项**。")


if __name__ == "__main__":
    main()
