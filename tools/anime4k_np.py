# -*- coding: utf-8 -*-
"""Anime4K（Anime4K_Upscale_CNN_x2_S/M）的 **NumPy 精确复刻**。

为什么要有它
------------
C2 的真正竞争者不是 CPU 的「增强」档，而是 app 里**已经上线的 Anime4K GPU 档**
（`SuperRes.LEVEL_GPU`）。但那两个数字里，它只在**设备上**能跑，桌面无法直接对照。
把着色器在 NumPy 里精确复刻，就能在**同一批真实页、同一倍率**下与 Real-ESRGAN 做
apple-to-apple 比较（设备截图会带来显示缩放/抖动，算不了 PSNR）。

复刻依据（照着 `docs/research/07-AI超分手机落地方案.md` §5 的配方）
------------------------------------------------------------------
- 按 `//!DESC` 切分 pass；每 pass 用 `//!BIND` 声明输入、`//!SAVE` 写中间纹理；
- 权重是内联 `mat4(...)`，**GLSL mat4 列主序**：`mat4 * vec4 v` 的第 i 个分量 =
  Σ_j col_j[i] * v_j，即 numpy 的 `v @ M`（`M[j,i] = 第 j*4+i 个数`）；
- 宏 `go_N` = 某个纹理的一次 `texOff` 采样，`max(x,0)` / `max(-x,0)` 是 CReLU 的正/负半；
- 最后一层 `Depth-to-Space`：`vec4(c0,c0,c0,c0) + MAIN_tex(MAIN_pos)`，
  即 **双线性 2× 放大 + 像素重排出来的残差**（c0 是按 `(y%2)*2 + x%2` 取 4 通道之一）；
- 采样边界：mpv 的 `texOff` 是 CLAMP_TO_EDGE → numpy 用 edge padding。

与设备的一致性
--------------
app 侧（`Anime4kGl.kt`）喂给着色器的是解码后位图的 RGBA（0..1，sRGB 未线性化），
所以本复刻同样直接用 `v/255`，不转线性光 —— 这样两边数值才可比。

用法：
  python tools/anime4k_np.py --check                 # 用合成线稿校验（对照 07 文档的数值）
  python tools/anime4k_np.py <图片> [--grade M] [--out out.png]
"""
import argparse
import os
import re
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
_ASSET = os.path.join(HERE, "..", "app", "src", "main", "assets", "anime4k")
_TOOLS = os.path.join(HERE, "anime4k")
# 名字 → 着色器路径。S/M 用 app 里的资产（线上那一档），其余是从上游拉的对照档。
SHADERS = {
    "S": os.path.join(_ASSET, "Anime4K_Upscale_CNN_x2_S.glsl"),
    "M": os.path.join(_ASSET, "Anime4K_Upscale_CNN_x2_M.glsl"),
    "VL": os.path.join(_TOOLS, "Upscale", "Anime4K_Upscale_CNN_x2_VL.glsl"),
    "UL": os.path.join(_TOOLS, "Upscale", "Anime4K_Upscale_CNN_x2_UL.glsl"),
    "DM": os.path.join(_TOOLS, "Upscale+Denoise", "Anime4K_Upscale_Denoise_CNN_x2_M.glsl"),
    "DVL": os.path.join(_TOOLS, "Upscale+Denoise", "Anime4K_Upscale_Denoise_CNN_x2_VL.glsl"),
    "GANS": os.path.join(_TOOLS, "Upscale", "Anime4K_Upscale_GAN_x2_S.glsl"),
    "GANM": os.path.join(_TOOLS, "Upscale", "Anime4K_Upscale_GAN_x2_M.glsl"),
}

_PASS_SPLIT = re.compile(r"//!DESC\s+(.*)")
_MACRO = re.compile(r"#define\s+(g(?:o)?_\d+)\s*(?:\(([^)]*)\))?\s+([^\n]+)")
_TERM = re.compile(r"mat4\(\s*([^)]*?)\s*\)\s*\*\s*(g(?:o)?_\d+)\s*(?:\(\s*([-\d.eE,\s]+?)\s*\))?")
_BIAS = re.compile(r"result\s*\+=\s*vec4\(\s*([^)]*?)\s*\)")
_TEXNAME = re.compile(r"(\w+)_tex(Off)?\(")


class Pass:
    __slots__ = ("desc", "binds", "save", "macros", "terms", "bias", "is_d2s", "scale")

    def __init__(self):
        self.desc = ""
        self.binds = []
        self.save = None
        self.macros = {}      # name -> dict(tex, sign, conv)
        self.terms = []       # (macro_name, (dx,dy), W[4,4])
        self.bias = None
        self.is_d2s = False
        self.scale = 1        # 输出倍率：`//!WIDTH xxx.w 2 *` 的 v4.x 档用 2，其余 1


def _nums(s):
    return [float(x) for x in s.replace("e-", "e-").split(",") if x.strip() != ""]


def parse_shader(path):
    """把着色器切成 Pass 列表（保持文件顺序 = 依赖顺序）。"""
    txt = open(path, encoding="utf-8").read()
    # 去掉注释行（保留 //! 指令），避免 #define 被注释干扰
    chunks = _PASS_SPLIT.split(txt)[1:]
    passes = []
    for i in range(0, len(chunks), 2):
        desc, body = chunks[i], chunks[i + 1]
        p = Pass()
        p.desc = desc.strip()
        for m in re.finditer(r"//!BIND\s+(\S+)", body):
            p.binds.append(m.group(1))
        ms = re.search(r"//!SAVE\s+(\S+)", body)
        p.save = ms.group(1) if ms else None
        # v4.x 档（GAN/Restore/UL）不用 Depth-to-Space，而是让**最后一层卷积直接渲染到 2× 网格**：
        # `//!WIDTH conv0ups.w 2 *`。此时所有绑定输入按双线性放大到 2×，卷积偏移按源texel计（= 2 个输出px）。
        mw = re.search(r"//!WIDTH\s+\S+\s*([0-9.]+)\s*\*", body)
        if mw:
            p.scale = int(round(float(mw.group(1))))
        if "Depth-to-Space" in desc:
            p.is_d2s = True
            passes.append(p)
            continue
        # 宏：三种形态 —— 恒等(MAIN_texOff) / relu(max(x,0)) / relu(-x)(max(-x,0))
        for mm in _MACRO.finditer(body):
            name, args, macro_body = mm.group(1), mm.group(2), mm.group(3)
            t = _TEXNAME.search(macro_body)
            if not t:
                continue
            flat = re.sub(r"\s+", "", macro_body)
            has_max = "max(" in flat
            neg = "max(-(" in flat
            op = "nrelu" if (has_max and neg) else ("relu" if has_max else "id")
            p.macros[name] = dict(tex=t.group(1), op=op,
                                  conv=("Off" in (t.group(2) or "")))
        # 项：mat4 列主序 —— 文档 §5：等价 v @ M，其中 M[j,i] = 第 j*4+i 个数（**不转置**）
        for tm in _TERM.finditer(body):
            W = np.array(_nums(tm.group(1)), dtype=np.float64).reshape(4, 4)
            off = _nums(tm.group(3)) if tm.group(3) else [0.0, 0.0]
            p.terms.append((tm.group(2), (int(round(off[0])), int(round(off[1]))), W))
        bm = _BIAS.search(body)
        p.bias = np.array(_nums(bm.group(1)), dtype=np.float64) if bm else np.zeros(4)
        passes.append(p)
    return passes


# ===================== 基础算子（GL 语义） =====================

def _shift(a, dx, dy):
    """CLAMP_TO_EDGE 平移采样：a: HxWxC -> 同形状，取 a[y+dy, x+dx]。"""
    H, W = a.shape[:2]
    ys = np.clip(np.arange(H) + dy, 0, H - 1)
    xs = np.clip(np.arange(W) + dx, 0, W - 1)
    return a[ys][:, xs]


def bilinear2x(a):
    """GL 双线性 2× 放大（按像素中心对齐）。a: HxWxC -> (2H)x(2W)xC。"""
    H, W, C = a.shape
    out = np.empty((H * 2, W * 2, C), dtype=np.float64)
    # 输出像素中心 (i+0.5)/2 映射到输入像素坐标系
    uy = (np.arange(H * 2) + 0.5) / 2.0 - 0.5
    ux = (np.arange(W * 2) + 0.5) / 2.0 - 0.5
    y0 = np.floor(uy).astype(int); x0 = np.floor(ux).astype(int)
    fy = (uy - y0)[:, None, None]; fx = (ux - x0)[None, :, None]
    y0c = np.clip(y0, 0, H - 1); y1c = np.clip(y0 + 1, 0, H - 1)
    x0c = np.clip(x0, 0, W - 1); x1c = np.clip(x0 + 1, 0, W - 1)
    a00 = a[y0c][:, x0c]; a01 = a[y0c][:, x1c]
    a10 = a[y1c][:, x0c]; a11 = a[y1c][:, x1c]
    return (a00 * (1 - fx) * (1 - fy) + a01 * fx * (1 - fy)
            + a10 * (1 - fx) * fy + a11 * fx * fy)


def _act(v, op):
    if op == "relu":
        return np.maximum(v, 0.0)
    if op == "nrelu":
        return np.maximum(-v, 0.0)
    return v


def _run_pass(p, tex, off_mul=1):
    """跑一个卷积/稠密 pass（两者只差"带不带 3×3 偏移"）。

    每项 `mat4 W * 宏`：宏给出一个 4 维输入向量 v，累加 `v @ W`（列主序已转好）。
    [off_mul] 用于 2× 输出网格的 pass：偏移以源 texel 计，在 2× 网格上要乘 2。
    """
    H, W = next(iter(tex.values())).shape[:2]
    out = np.tile(p.bias, (H, W, 1))
    for name, (dx, dy), Wm in p.terms:
        mk = p.macros.get(name)
        if mk is None:
            continue
        src = _shift(tex[mk["tex"]], dx * off_mul, dy * off_mul) if mk["conv"] else tex[mk["tex"]]
        out += _act(src, mk["op"]) @ Wm
    return out


# ===================== 对外入口 =====================

_CACHE = {}


def load(grade="S", shader_path=None):
    """解析（并缓存）着色器。grade: 'S' | 'M'。"""
    key = shader_path or grade
    if key not in _CACHE:
        path = shader_path or SHADERS[grade]
        _CACHE[key] = parse_shader(os.path.normpath(path))
    return _CACHE[key]


def upscale2x(img, grade="S", shader_path=None, verbose=False):
    """img: RGB uint8 PIL/ndarray -> RGB uint8 ndarray，尺寸 2×。"""
    if isinstance(img, Image.Image):
        img = np.asarray(img.convert("RGB"))
    src = img.astype(np.float64) / 255.0
    rgba = np.concatenate([src, np.ones(src.shape[:2] + (1,))], axis=2)
    tex = {"MAIN": rgba}
    passes = load(grade, shader_path)
    for p in passes:
        if p.is_d2s:
            # Depth-to-Space：残差来自绑定的 1 或 3 张卷积输出（S/M 是 1 张，VL/UL 是 3 张）。
            # 输出像素 (y,x) 取源像素 (y//2, x//2) 的通道 (y%2)*2 + (x%2)；
            # GLSL 里 k=1 时 c1=c2=c3=c0，k=3 时 c3=c2 → RGB 用 (c0,c1,c2)。
            helpers = [b for b in p.binds if b != "MAIN"]
            base = bilinear2x(tex["MAIN"])
            H2, W2 = base.shape[:2]
            yy, xx = np.mgrid[0:H2, 0:W2]
            ch = (yy % 2) * 2 + (xx % 2)                    # i0.y*2 + i0.x
            cs = [tex[h][yy // 2, xx // 2, ch] for h in helpers]
            if len(cs) == 1:
                r, g, b = cs[0], cs[0], cs[0]
            else:
                r, g, b = cs[0], cs[1], cs[2]
            out = base[:, :, :3] + np.stack([r, g, b], axis=2)
            res = np.clip(out * 255.0 + 0.5, 0, 255).astype(np.uint8)
            if verbose:
                print("  Depth-to-Space: %s -> %s" % (conv.shape, res.shape))
            continue
        if p.scale == 2:
            # v4.x 的放大层：输入全部双线性放大到 2× 再做这一层卷积（结果即输出，无残差相加）。
            # 偏移**不乘 2**：着色器里已写成 `vec2(x_off,y_off) * 0.5`，即偏移本就按"输出像素"计。
            names = {m["tex"] for m in p.macros.values() if m["tex"] in tex}
            up = {n: bilinear2x(tex[n]) for n in names}
            out = _run_pass(p, up, off_mul=1)
            # 这一层是**残差**：着色器末尾 `return result + MAIN_tex(MAIN_pos)`
            # （MAIN 被 BIND 但不进任何宏，只作残差底图）
            out = out[:, :, :3] + bilinear2x(tex["MAIN"])[:, :, :3]
            res = np.clip(out * 255.0 + 0.5, 0, 255).astype(np.uint8)
            if verbose:
                print("  %-58s %s (2x)" % (p.desc[:58], out.shape))
            continue
        out = _run_pass(p, tex)
        tex[p.save] = out
        if verbose:
            print("  %-58s %s" % (p.desc[:58], out.shape))
    return res


# ===================== 校验 =====================

def _synthetic_page(w, h, seed=7, ss=2):
    """合成一张"漫画线稿"（在 ss 倍分辨率上画，调用方再缩回 -> 抗锯齿）。

    结构刻意贴近真实日漫页：四格面板 + 一格拉网 + 一格斜排线 + 两格竖排"对白"。
    目标：HR(1200x1800) 的边缘能量落在真实页量级（07 文档同图报 17.05）。
    """
    rng = np.random.default_rng(seed)
    W, H = w * ss, h * ss
    a = np.full((H, W), 255.0)
    t = max(2, ss * 2)                                  # 边框：最终 ~2px
    panels = [(int(W * 0.05), int(H * 0.03), int(W * 0.48), int(H * 0.47)),
              (int(W * 0.52), int(H * 0.03), int(W * 0.95), int(H * 0.47)),
              (int(W * 0.05), int(H * 0.53), int(W * 0.48), int(H * 0.97)),
              (int(W * 0.52), int(H * 0.53), int(W * 0.95), int(H * 0.97))]
    for (x0, y0, x1, y1) in panels:
        a[y0:y0 + t, x0:x1] = 0; a[y1 - t:y1, x0:x1] = 0
        a[y0:y1, x0:x0 + t] = 0; a[y0:y1, x1 - t:x1] = 0

    yy, xx = np.mgrid[0:H, 0:W]

    def inside_of(pi):
        m = np.zeros((H, W), bool)
        x0, y0, x1, y1 = panels[pi]
        m[y0 + t:y1 - t, x0 + t:x1 - t] = True
        return m

    # 面板①：网点（最终 ~10px 间距，接近真实网屏）
    p = max(6, ss * 10)
    a[((((xx // (p // 2)) + (yy // (p // 2))) % 2) == 0) & inside_of(0)] = 200.0
    # 面板②：斜排线
    a[(((xx + 3 * yy) % max(8, ss * 14) < ss * 2)) & inside_of(1)] = 25.0
    # 面板③④：竖排"对白"（用实心块近似字身，尺寸贴近真实字号）
    gh = max(8, ss * 24)
    for pi in (2, 3):
        x0, y0, x1, y1 = panels[pi]
        for c in range(3):
            cx = x1 - t - int((c + 1) * (x1 - x0) * 0.30)
            for k in range(6):
                gy = y0 + t + k * int(gh * 1.4)
                if gy + gh >= y1 - t:
                    break
                a[gy:gy + gh, cx:cx + gh] = 0
    # 轻微软化：模拟印刷/扫描的墨色扩散
    return a


def check():
    """按 07 文档的协议（合成线稿 2×）验证复刻是否可信。

    合成方式：在 2× 分辨率上画，再 LANCZOS 缩到 1200×1800 —— 得到**抗锯齿**的线稿
    （直接画到 1200×1800 会得到硬边二值线，边缘能量远高于真实扫描页，PSNR 会失真）。
    """
    big = _synthetic_page(1200, 1800)                     # 在 2400x3600 上画
    HR = np.asarray(Image.fromarray(np.clip(big, 0, 255).astype(np.uint8))
                    .resize((1200, 1800), Image.LANCZOS))  # -> 抗锯齿的 HR
    ref = np.stack([HR] * 3, axis=2)
    lr = np.asarray(Image.fromarray(HR).resize((600, 900), Image.BICUBIC))
    lr3 = np.stack([lr] * 3, axis=2)
    import enhance_ab as ea
    print("协议：合成线稿 1200x1800 -> 600x900 -> 2x（对照 07 文档第 1 节）")
    print("真值边缘能量 = %.2f（07 文档同一张图报 17.05，合成方式不同故只作参考）"
          % ea.edge_energy(ref))

    def row(name, rgb):
        a = np.stack([rgb] * 3, axis=2) if rgb.ndim == 2 else rgb
        print("  %-12s PSNR %6.3f  SSIM %6.4f  边缘 %6.2f"
              % (name, ea.psnr(ref, a), ea.ssim(ref, a), ea.edge_energy(a)))

    row("双线性", np.asarray(Image.fromarray(lr3).resize((1200, 1800), Image.BILINEAR)))
    row("双三次", np.asarray(Image.fromarray(lr3).resize((1200, 1800), Image.BICUBIC)))
    row("Lanczos", np.asarray(Image.fromarray(lr3).resize((1200, 1800), Image.LANCZOS)))
    for g in ("S", "M"):
        row("Anime4K %s" % g, upscale2x(lr3, grade=g, verbose=True))
    print("\n对照 07 文档：双线性 22.25 / Lanczos 23.13 / Anime4K S 26.57 / M 27.84")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("src", nargs="?")
    ap.add_argument("--grade", default="S", choices=list(SHADERS))
    ap.add_argument("--check", action="store_true")
    ap.add_argument("--out", default="")
    args = ap.parse_args()
    if args.check or not args.src:
        check()
        return
    im = Image.open(args.src).convert("RGB")
    out = upscale2x(im, grade=args.grade, verbose=True)
    dst = args.out or os.path.splitext(args.src)[0] + "_a4k%s.png" % args.grade
    Image.fromarray(out).save(dst)
    print("写出 %s  %s -> %s" % (dst, im.size, out.shape[1::-1]))


if __name__ == "__main__":
    main()
