# -*- coding: utf-8 -*-
"""C2 效果验证：把「现有增强档」与「Real-ESRGAN(动漫)」在同一张退化图上做 A/B。

为什么这么做（见 docs/design/C2-RealESRGAN评估.md §6）：
  先花半天验证"CNN 到底比现有增强档好多少"，差距不明显就直接不做 C2，
  比先写 500 行 native 胶水便宜得多。

方法（可复现）：
  1. HR = 一张真实页（默认 tools/ocr_models/spike-sample-page.jpg）
  2. LR = HR 按 1/scale 双三次下采样（模拟"低清源/老扫描"），可选再叠 JPEG 压缩
  3. 三种上采样到 HR 尺寸：
       bicubic         —— PIL BICUBIC（= Catmull-Rom，与 app Resample.kt 同核）
       bicubic+usm     —— 上面的结果再过一遍 app 的 SuperResFilter 口径
                          （strength=0.70 / r=2 / 边缘自适应 EDGE_LO=4,EDGE_HI=24 / haloSlack=32）
       realesrgan      —— RealESRGAN animevideov3 x4 ONNX 推理，再缩到 HR 尺寸
  4. 指标：PSNR / SSIM（对 HR 真值的亮度通道）+ 并排放大图供肉眼判断

用法:
  python tools/enhance_ab.py                        # 用默认页、scale=4
  python tools/enhance_ab.py <img> --scale 2 --jpeg 35 --outdir tools/enhance_ab_out
"""
import argparse
import os
import sys

import numpy as np
from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_SRC = os.path.join(HERE, "ocr_models", "spike-sample-page.jpg")
MODEL_PATH = os.path.join(HERE, "enhance_models", "RealESR-AnimeVideo-v3_x4.onnx")

# ---- app SuperResFilter.kt 的参数（增强档 / LEVEL_ENHANCE=2）----
USM_STRENGTH = 0.70
USM_RADIUS = 2
EDGE_LO = 4.0
EDGE_HI = 24.0
HALO_SLACK = 32


# ===================== 指标 =====================

def _luma(rgb):
    a = rgb.astype(np.float64)
    return 0.299 * a[..., 0] + 0.587 * a[..., 1] + 0.114 * a[..., 2]


def psnr(a, b):
    """a,b: HxWx3 uint8。"""
    mse = np.mean((a.astype(np.float64) - b.astype(np.float64)) ** 2)
    if mse <= 1e-12:
        return 99.0
    return 10.0 * np.log10(255.0 * 255.0 / mse)


def _gauss_kernel(sigma, size):
    x = np.arange(size) - size // 2
    k1 = np.exp(-(x ** 2) / (2 * sigma ** 2))
    k = np.outer(k1, k1)
    return k / k.sum()


def _conv2d(img, k):
    """same 卷积（边缘用 edge padding），img: HxW float64。"""
    r = k.shape[0] // 2
    p = np.pad(img, r, mode="edge")
    out = np.zeros_like(img)
    for dy in range(k.shape[0]):
        for dx in range(k.shape[1]):
            if k[dy, dx] != 0:
                out += k[dy, dx] * p[dy:dy + img.shape[0], dx:dx + img.shape[1]]
    return out


def ssim(a, b, sigma=1.5, size=11):
    """a,b: HxWx3 uint8 -> 亮度通道上的 SSIM 均值。"""
    x = _luma(a)
    y = _luma(b)
    C1 = (0.01 * 255) ** 2
    C2 = (0.03 * 255) ** 2
    k = _gauss_kernel(sigma, size)
    mu_x = _conv2d(x, k)
    mu_y = _conv2d(y, k)
    xx = _conv2d(x * x, k) - mu_x * mu_x
    yy = _conv2d(y * y, k) - mu_y * mu_y
    xy = _conv2d(x * y, k) - mu_x * mu_y
    s = ((2 * mu_x * mu_y + C1) * (2 * xy + C2)) / ((mu_x ** 2 + mu_y ** 2 + C1) * (xx + yy + C2))
    return float(s.mean())


def edge_energy(img):
    g = _luma(img)
    lap = (4 * g[1:-1, 1:-1] - g[:-2, 1:-1] - g[2:, 1:-1] - g[1:-1, :-2] - g[1:-1, 2:])
    return float(np.mean(np.abs(lap)))


# ===================== app 增强档（USM）复现 =====================

def app_usm(img):
    """复现 SuperResFilter.unsharpInPlace（增强档）。img: RGB PIL。"""
    arr = np.asarray(img.convert("RGB"), dtype=np.float64)
    out = arr.copy()
    h, w = arr.shape[:2]
    ksize = 2 * USM_RADIUS + 1
    for c in range(3):
        ch = arr[..., c]
        pim = Image.fromarray(np.clip(ch, 0, 255).astype(np.uint8), mode="L")
        blur = np.asarray(pim.filter(ImageFilter.BoxBlur(USM_RADIUS)), dtype=np.float64)
        mn = np.asarray(pim.filter(ImageFilter.MinFilter(ksize)), dtype=np.float64)
        mx = np.asarray(pim.filter(ImageFilter.MaxFilter(ksize)), dtype=np.float64)
        edge = np.abs(ch - blur)
        kk = USM_STRENGTH * np.clip((edge - EDGE_LO) / (EDGE_HI - EDGE_LO), 0.0, 1.0)
        res = ch + kk * (ch - blur)
        lo = np.clip(mn - HALO_SLACK, 0, 255)
        hi = np.clip(mx + HALO_SLACK, 0, 255)
        out[..., c] = np.clip(res, lo, hi)
    return Image.fromarray(np.clip(out, 0, 255).astype(np.uint8), "RGB")


# ===================== Real-ESRGAN =====================

def realesrgan(lr, model_path=MODEL_PATH, tile=512, sess=None):
    """lr: RGB PIL -> x4 RGB PIL。分块推理，避免大图爆内存。

    sess 可传入已建好的 InferenceSession，批量评测时避免反复加载模型。
    """
    if sess is None:
        import onnxruntime as ort
        sess = ort.InferenceSession(model_path, providers=["CPUExecutionProvider"])
    iname = sess.get_inputs()[0].name
    arr = np.asarray(lr.convert("RGB"), dtype=np.float32) / 255.0
    h, w = arr.shape[:2]
    out = np.zeros((h * 4, w * 4, 3), dtype=np.float32)
    for y in range(0, h, tile):
        for x in range(0, w, tile):
            cy = min(y + tile, h)
            cx = min(x + tile, w)
            patch = arr[y:cy, x:cx]
            inp = np.transpose(patch, (2, 0, 1))[None, ...]
            o = sess.run(None, {iname: inp})[0]
            o = np.clip(np.transpose(o[0], (1, 2, 0)), 0, 1)
            out[y * 4:cy * 4, x * 4:cx * 4] = o
    return Image.fromarray((out * 255.0 + 0.5).astype(np.uint8), "RGB")


# ===================== 主流程 =====================

def degrade(hr, scale, jpeg=None, blur=0.0, noise=0.0):
    """HR -> LR（1/scale 双三次下采样，可选先轻微模糊 + 噪点 + JPEG 压缩）。

    老扫描的退化链条：先糊（对焦/复印）→ 采样降低 → 传感器/印刷噪点 → JPEG 压缩。
    """
    w, h = hr.size
    lw, lh = max(1, round(w / scale)), max(1, round(h / scale))
    lr = hr
    if blur > 0:
        lr = lr.filter(ImageFilter.GaussianBlur(blur))
    lr = lr.resize((lw, lh), Image.BICUBIC)
    if noise > 0:
        rng = np.random.default_rng(20261018)   # 固定种子：结果可复现
        a = np.asarray(lr.convert("RGB"), dtype=np.float64)
        a = a + rng.normal(0.0, noise, a.shape)
        lr = Image.fromarray(np.clip(a, 0, 255).astype(np.uint8), "RGB")
    if jpeg:
        import io
        buf = io.BytesIO()
        lr.convert("RGB").save(buf, "JPEG", quality=jpeg)
        buf.seek(0)
        lr = Image.open(buf).convert("RGB")
    return lr


def side_by_side(panels, labels, out_path, crop=None, zoom=2):
    """panels: [(PIL, label)] 并排成一张图；crop=(l,t,r,b) 比例(0-1)。"""
    imgs = []
    for im, _ in panels:
        c = im
        if crop:
            W, H = im.size
            box = (int(W * crop[0]), int(H * crop[1]), int(W * crop[2]), int(H * crop[3]))
            c = im.crop(box)
        imgs.append(c.resize((c.width * zoom, c.height * zoom), Image.NEAREST))
    W = sum(i.width for i in imgs) + 8 * (len(imgs) - 1)
    H = max(i.height for i in imgs) + 24
    canvas = Image.new("RGB", (W, H), "white")
    x = 0
    from PIL import ImageDraw
    d = ImageDraw.Draw(canvas)
    for im, lab in zip(imgs, labels):
        canvas.paste(im, (x, 24))
        d.text((x + 4, 6), lab, fill=(0, 0, 0))
        x += im.width + 8
    canvas.save(out_path)
    return out_path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src", nargs="?", default=DEFAULT_SRC)
    ap.add_argument("--scale", type=float, default=4.0)
    ap.add_argument("--jpeg", type=int, default=0, help="0=不压缩")
    ap.add_argument("--blur", type=float, default=0.0)
    ap.add_argument("--noise", type=float, default=0.0, help="高斯噪点 sigma（老扫描用）")
    ap.add_argument("--scan", action="store_true",
                    help="老扫描预设：blur 0.8 + JPEG30 + noise 6（覆盖 --blur/--jpeg/--noise）")
    ap.add_argument("--outdir", default=os.path.join(HERE, "enhance_ab_out"))
    args = ap.parse_args()

    if args.scan:
        args.blur, args.jpeg, args.noise = 0.8, 30, 6.0

    os.makedirs(args.outdir, exist_ok=True)
    name = os.path.splitext(os.path.basename(args.src))[0]

    hr = Image.open(args.src).convert("RGB")
    # 裁到 4 的倍数（推理友好）
    W, H = hr.size
    hr = hr.crop((0, 0, W - W % 4, H - H % 4))
    lr = degrade(hr, args.scale, args.jpeg, args.blur, args.noise)
    print("源 %s  HR=%s  LR=%s  scale=%.2f jpeg=%s blur=%.1f noise=%.1f"
          % (name, hr.size, lr.size, args.scale, args.jpeg, args.blur, args.noise))

    bicubic = lr.resize(hr.size, Image.BICUBIC)
    enh = app_usm(bicubic)

    esr = realesrgan(lr)
    if esr.size != hr.size:
        esr = esr.resize(hr.size, Image.LANCZOS)

    hr_a = np.asarray(hr)
    results = [
        (bicubic, "LR(bicubic)"),
        (enh, "bicubic+USM"),
        (esr, "RealESRGAN"),
    ]

    print("\n%-14s %8s %8s %10s" % ("方法", "PSNR", "SSIM", "边缘能量"))
    print("%-14s %8s %8s %10.3f" % ("HR(参考)", "-", "-", edge_energy(hr_a)))
    for im, lab in results:
        a = np.asarray(im)
        print("%-14s %8.3f %8.4f %10.3f" % (lab, psnr(hr_a, a), ssim(hr_a, a), edge_energy(a)))

    # 并排图：整页缩略 + 中央放大（panels 统一为 (img, label)）
    crop = (0.30, 0.15, 0.62, 0.45)
    panels = [(hr, "HR(truth)")] + results
    labels = [lab for _, lab in panels]
    full = side_by_side(panels, labels, os.path.join(args.outdir, "%s_full.png" % name), zoom=1)
    zoom = side_by_side(panels, labels, os.path.join(args.outdir, "%s_zoom.png" % name), crop=crop, zoom=2)
    # 各自单独存一份便于细看
    for im, lab in results:
        im.save(os.path.join(args.outdir, "%s_%s.png" % (name, lab.replace("(", "_").replace(")", "").replace("+", "p"))))
    print("\n并排图: %s\n放大图: %s" % (full, zoom))


if __name__ == "__main__":
    main()
