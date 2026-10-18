# -*- coding: utf-8 -*-
"""用真实漫画页做 C2 评测（取代原来"1 张真实页 + 合成退化"的做法）。

与 enhance_ab.py 的分工：
  enhance_ab.py        —— 单张、可指定退化参数的"显微镜"，用来定位现象；
  enhance_real_eval.py —— 真实样本集上的"体检"，用来下结论（本文件）。

两套样本（tools/real_samples.json，由 pick_real_samples.py 生成）：
  hr     : 900~1707px 真实页 -> 当成 HR 真值，下采样模拟低清，可算 PSNR/SSIM；
  lowres : 442~458x640 真实页 -> **它本身就是真实低清源**（上屏即 ~2x），
           没有真值，只能算无参考指标 —— 但这恰是阅读器最真实的场景。

指标（漫画阅读器真正在乎的）：
  1. 边缘能量        —— 线条是否"实心"（越大越像印刷黑线）
  2. 平坦区噪声 σ     —— 背景是否干净（USM 会放大噪点，CNN 会压掉）
  3. OCR 可读字数/置信 —— 放大后**能读出多少字**（复用 tools/ocr_models 的 det/rec）
  4. PSNR/SSIM       —— 仅 hr 集有真值时才有
并排出图，crop 自动对准"最大的那个对白框"（保证看到的是有内容的地方）。

用法:
  python tools/enhance_real_eval.py                 # 两套都跑
  python tools/enhance_real_eval.py --set lowres --scale 2
  python tools/enhance_real_eval.py --no-ocr        # 跳过 OCR（快）
"""
import argparse
import json
import os
import sys

import numpy as np
from PIL import Image, ImageFilter

Image.MAX_IMAGE_PIXELS = None

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "ocr_models"))

import enhance_ab as ea                     # noqa: E402  复用 app_usm/degrade/指标/拼图
import ocr_ref2 as ja                       # noqa: E402  日文 rec
import ocr_ref_ch as ch                     # noqa: E402  中文 rec
import anime4k_np as a4k                    # noqa: E402  Anime4K 着色器的 NumPy 复刻

INDEX = os.path.join(HERE, "real_samples.json")
OUT_DIR = os.path.join(HERE, "enhance_real_eval_out")

METHODS = ["bicubic", "bicubic+USM", "Anime4K-S", "Anime4K-M", "Anime4K-VL", "Anime4K-UL",
           "Anime4K-DM", "Anime4K-DVL", "Anime4K-GANS", "Anime4K-GANM", "RealESRGAN"]
A4K_GRADES = {"Anime4K-S": "S", "Anime4K-M": "M", "Anime4K-VL": "VL", "Anime4K-UL": "UL",
              "Anime4K-DM": "DM", "Anime4K-DVL": "DVL",
              "Anime4K-GANS": "GANS", "Anime4K-GANM": "GANM"}
# 并排图里省掉 Anime4K-S（M 是它在 app 里的实际默认竞争者），免得一张图太宽
VISUAL = ["bicubic", "bicubic+USM", "Anime4K-M", "RealESRGAN"]


# ===================== 无参考指标 =====================

def _box_mean(a, r):
    """均匀盒滤波均值（积分图实现，不依赖 scipy）。a: HxW float64。"""
    pad = np.pad(a, r, mode="edge")
    c = np.cumsum(np.cumsum(pad, axis=0), axis=1)
    c = np.pad(c, ((1, 0), (1, 0)))
    H, W = a.shape
    k = 2 * r + 1
    s = c[k:k + H, k:k + W] - c[0:H, k:k + W] - c[k:k + H, 0:W] + c[0:H, 0:W]
    return s / float(k * k)


def local_var(g, r=3):
    m = _box_mean(g, r)
    m2 = _box_mean(g * g, r)
    return np.maximum(m2 - m * m, 0.0)


def flat_sigma(img, mask):
    """平坦区内的噪声 σ：mask 为 True 的地方才算（mask 由 bicubic 结果定，三法共用）。"""
    g = ea._luma(np.asarray(img))
    v = local_var(g, 3)
    if mask.sum() < 50:
        return float("nan")
    return float(np.sqrt(v[mask].mean()))


def flat_mask_of(img, thr=4.0):
    """局部方差 < thr 的区域当作"平坦背景"。"""
    g = ea._luma(np.asarray(img))
    return local_var(g, 3) < thr


# ===================== OCR =====================

class Ocr:
    """两种语言识别器 + 一次会话缓存。语言按源图探测（谁读出的字多且置信高就用谁）。"""

    def __init__(self):
        import onnxruntime as ort
        ort.set_default_logger_severity(3)
        self.det = ort.InferenceSession(os.path.join(HERE, "ocr_models", "det.onnx"),
                                        providers=["CPUExecutionProvider"])
        self.recs = {
            "ja": (ja, ort.InferenceSession(os.path.join(HERE, "ocr_models", "rec_ja_v3.onnx"),
                                            providers=["CPUExecutionProvider"]),
                   ja.load_chars()),
            "ch": (ch, ort.InferenceSession(os.path.join(HERE, "ocr_models", "rec_ch.onnx"),
                                            providers=["CPUExecutionProvider"]),
                   ch.load_chars()),
        }

    def run(self, lang, arr, max_side=1600):
        mod, rec, chars = self.recs[lang]
        prob, sx, sy = mod.det_map(self.det, arr, max_side=max_side)
        raw = mod.components((prob > 0.3).astype(np.uint8), prob)
        merged = mod.merge_boxes(raw)
        boxes = [[int(b[0] * sx), int(b[1] * sy), int(b[2] * sx), int(b[3] * sy)]
                 for b in merged]
        boxes = [b for b in boxes if (b[2] - b[0]) > 8 and (b[3] - b[1]) > 8]
        nchar, confs, texts = 0, [], []
        for b in boxes:
            t, _v, c = mod.rec_text(rec, arr, b, chars)
            t = t.strip()
            if t:
                nchar += len(t)
                confs.append(c)
                texts.append(t)
        return dict(chars=nchar, conf=float(np.mean(confs)) if confs else 0.0,
                    boxes=len(boxes), texts=texts, bigbox=self._biggest(boxes, arr.shape[:2]))

    @staticmethod
    def _biggest(boxes, hw):
        if not boxes:
            return None
        H, W = hw
        b = max(boxes, key=lambda b: (b[2] - b[0]) * (b[3] - b[1]))
        return b

    def probe_lang(self, arr):
        """源图上跑两种语言，按 chars*conf 选更合适的那个。"""
        best, best_score = "ja", -1
        for lang in ("ja", "ch"):
            r = self.run(lang, arr, max_side=960)
            sc = r["chars"] * r["conf"]
            if sc > best_score:
                best, best_score = lang, sc
        return best


# ===================== 主流程 =====================

def crop_around(im, box, pad=40, zoom=2):
    W, H = im.size
    x0, y0, x1, y1 = box
    x0 = max(0, x0 - pad); y0 = max(0, y0 - pad)
    x1 = min(W, x1 + pad); y1 = min(H, y1 + pad)
    if x1 - x0 < 16 or y1 - y0 < 16:
        x0, y0, x1, y1 = W // 4, H // 4, W * 3 // 4, H * 3 // 4
    c = im.crop((x0, y0, x1, y1))
    return c.resize((c.width * zoom, c.height * zoom), Image.NEAREST)


def eval_one(sample, scale, ocr, esr_sess, outdir, do_ocr=True):
    tag = sample["set"]
    path = os.path.join(HERE, sample["file"])
    img = Image.open(path).convert("RGB")

    if tag == "hr":
        hr = img
        lr = ea.degrade(hr, scale)
        target = hr.size
        ref = np.asarray(hr)
    else:
        hr, ref = None, None
        lr = img
        target = (int(round(lr.width * scale)), int(round(lr.height * scale)))

    bicubic = lr.resize(target, Image.BICUBIC)
    usm = ea.app_usm(bicubic)
    esr = ea.realesrgan(lr, sess=esr_sess)
    if esr.size != target:
        esr = esr.resize(target, Image.LANCZOS)
    panels = {"bicubic": bicubic, "bicubic+USM": usm, "RealESRGAN": esr}
    if abs(scale - 2.0) < 1e-6:
        for name, g in A4K_GRADES.items():
            o = Image.fromarray(a4k.upscale2x(lr, grade=g))
            if o.size != target:
                o = o.resize(target, Image.LANCZOS)
            panels[name] = o
    else:
        print("    （scale=%g != 2，跳过 Anime4K：它只做 x2）" % scale)
    keys = [k for k in METHODS if k in panels]

    arrs = {k: np.asarray(v) for k, v in panels.items()}
    mask = flat_mask_of(bicubic)

    res = {"file": sample["file"], "src": sample["src"], "set": tag,
           "src_size": [img.width, img.height], "target": list(target)}

    if do_ocr:
        lang = ocr.probe_lang(np.asarray(bicubic))
        res["lang"] = lang
        bigbox = None
    else:
        lang, bigbox = None, None

    for k in keys:
        r = {"edge": ea.edge_energy(arrs[k]), "flat_sigma": flat_sigma(panels[k], mask)}
        if ref is not None:
            r["psnr"] = ea.psnr(ref, arrs[k])
            r["ssim"] = ea.ssim(ref, arrs[k])
        if do_ocr:
            o = ocr.run(lang, arrs[k])
            r.update(ocr_chars=o["chars"], ocr_conf=o["conf"], ocr_boxes=o["boxes"])
            if bigbox is None and o["bigbox"]:
                bigbox = o["bigbox"]
        res[k] = r

    if ref is not None:
        res["HR"] = {"edge": ea.edge_energy(ref)}

    # 并排图：裁到最大的对白框，最能看出差别
    if bigbox is None:
        W, H = target
        bigbox = [W // 4, H // 4, W * 3 // 4, H * 3 // 4]
    order = (["HR"] if ref is not None else []) + [k for k in VISUAL if k in panels]
    pl = []
    for k in order:
        im = hr if k == "HR" else panels[k]
        pl.append((crop_around(im, bigbox, pad=40, zoom=2), k))
    name = os.path.splitext(os.path.basename(sample["file"]))[0]
    outp = os.path.join(outdir, "%s_%s_zoom.png" % (tag, name))
    ea.side_by_side(pl, [l for _, l in pl], outp, crop=None, zoom=1)
    res["zoom_png"] = os.path.relpath(outp, HERE).replace("\\", "/")
    return res


def print_table(rows):
    keys = ["PSNR", "SSIM", "边缘", "平坦σ", "OCR字", "OCR置信"]
    print("  %-26s %8s %8s %8s %8s %8s %8s" % ("样本/方法", *keys))
    for r in rows:
        label = "%s(%dx%d)" % (os.path.basename(r["file"]), *r["src_size"])
        for k in [m for m in METHODS if m in r]:
            d = r[k]
            print("  %-26s %8s %8s %8.2f %8.2f %8s %8s"
                  % (label if k == METHODS[0] else "",
                     ("%.2f" % d["psnr"]) if "psnr" in d else "-",
                     ("%.4f" % d["ssim"]) if "ssim" in d else "-",
                     d["edge"], d["flat_sigma"],
                     d.get("ocr_chars", "-"), ("%.3f" % d["ocr_conf"]) if "ocr_conf" in d else "-"))
            label = ""


def aggregate(rows):
    present = [m for m in METHODS if any(m in r for r in rows)]
    agg = {k: {} for k in present}
    for k in present:
        for f in ("edge", "flat_sigma", "ocr_chars", "ocr_conf", "psnr", "ssim"):
            vals = [r[k][f] for r in rows if m_has(r, k, f) and not np.isnan(r[k][f])]
            if vals:
                agg[k][f] = float(np.mean(vals))
    return agg


def m_has(r, k, f):
    return k in r and f in r[k]


def print_agg(agg, has_ref, do_ocr):
    print("\n  == 均值 ==")
    hdr = ["边缘", "平坦σ"] + (["OCR字", "OCR置信"] if do_ocr else []) + (["PSNR", "SSIM"] if has_ref else [])
    print("  %-14s %s" % ("方法", " ".join("%8s" % h for h in hdr)))
    for k in [m for m in METHODS if m in agg]:
        a = agg[k]
        vals = ["%8.2f" % a["edge"], "%8.2f" % a["flat_sigma"]]
        if do_ocr:
            vals += ["%8.1f" % a.get("ocr_chars", 0), "%8.3f" % a.get("ocr_conf", 0)]
        if has_ref:
            vals += ["%8.2f" % a.get("psnr", 0), "%8.4f" % a.get("ssim", 0)]
        print("  %-14s %s" % (k, " ".join(vals)))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--set", dest="which", default="both", choices=["hr", "lowres", "both"])
    ap.add_argument("--scale", type=float, default=2.0)
    ap.add_argument("--no-ocr", action="store_true")
    ap.add_argument("--limit", type=int, default=0, help="每套只用前 N 张（调试）")
    args = ap.parse_args()

    with open(INDEX, encoding="utf-8") as f:
        samples = json.load(f)["samples"]
    sets = ["hr", "lowres"] if args.which == "both" else [args.which]
    samples = [s for s in samples if s["set"] in sets]
    if args.limit:
        keep, seen = [], {}
        for s in samples:
            seen[s["set"]] = seen.get(s["set"], 0) + 1
            if seen[s["set"]] <= args.limit:
                keep.append(s)
        samples = keep

    from enhance_ab import realesrgan  # noqa: F401  (仅确保 import 生效)
    import onnxruntime as ort
    ort.set_default_logger_severity(3)
    esr_sess = ort.InferenceSession(ea.MODEL_PATH, providers=["CPUExecutionProvider"])

    ocr = None if args.no_ocr else Ocr()
    os.makedirs(OUT_DIR, exist_ok=True)

    allres = {}
    for tag in sets:
        rows = [s for s in samples if s["set"] == tag]
        if not rows:
            continue
        print("\n" + "=" * 120)
        print("集合 %s：%d 张，放大 %gx（%s）"
              % (tag, len(rows), args.scale,
                 "有 HR 真值" if tag == "hr" else "真实低清源，无真值"))
        print("=" * 120)
        res = []
        for s in rows:
            print("  ... %s" % os.path.basename(s["file"]))
            r = eval_one(s, args.scale, ocr, esr_sess, OUT_DIR, do_ocr=not args.no_ocr)
            res.append(r)
        print_table(res)
        agg = aggregate(res)
        print_agg(agg, has_ref=(tag == "hr"), do_ocr=not args.no_ocr)
        allres[tag] = {"rows": res, "agg": agg}

    outp = os.path.join(OUT_DIR, "results.json")
    with open(outp, "w", encoding="utf-8") as f:
        json.dump(allres, f, ensure_ascii=False, indent=2)
    print("\n结果 JSON: %s\n并排图: %s\\*.png" % (outp, OUT_DIR))


if __name__ == "__main__":
    main()
