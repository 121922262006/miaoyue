#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""PC 侧上色：ColorizeDiffusion 出色度 + 我们的 keep-luma 贴回 + 彩度增益。

## 这是什么（`docs/评测-20261102-双模型串联可行性验证.md` / `docs/评估-20261102-参考条件模型移植闸门.md`）

手机端跑不动参考条件模型（Kirin 960 差两个数量级），所以让它在 PC 侧跑，
App 只读上色好的图。本工具就是那个"PC 侧产出器"：**真黑白页进，彩色页出**。

串联三层（三层各自解决一件事，缺一层就废）：

1. **色度来源** = ColorizeDiffusion（角色对齐参考彩页，最差大簇 7~14°）
2. **贴回方式** = `composeKeepLuma`（只取色度，亮度/线稿来自原页 → 不渗色）
3. **浓度** = p75 彩度增益（CD 输出比作者淡，×1.3~1.5 补回）

## 关键：CD 的输出是 letterbox 的

`data/preprocessing.resize_and_pad` 把线稿按长边缩到 512 后**居中补白边**
（800×1136 → 360×512，两侧各 76 列白）。模型的 512² 输出保留这个几何：
内容在中央 360×512，两侧是被"顺手涂了一点色"的空白区。
**必须先裁掉再拉回原尺寸**——直接整图 resize 会横向放大 1.42 倍，色块错位
（`align2.py` 实测：正确裁切后 p69 彩度 0.085→0.121）。

## 用法

```bash
PY=/c/Users/17003/.zcode/workspace/default/colorize_cd/venv/Scripts/python.exe

# 单页（最常用：先看效果）
$PY -X utf8 tools/cd_colorize.py --page 某页.png --ref 彩页.png --out out/

# 整本（参考页默认取书里第一张彩页；已存在的输出自动跳过）
$PY -X utf8 tools/cd_colorize.py --book tools/real_book/book69.cbz --pages 30-32 --out out/

# 只取证 CD 原始输出（不贴回），看模型本来涂成什么样
$PY -X utf8 tools/cd_colorize.py --page p.png --ref ref.png --out out/ --dump-cd
```

模型只加载一次，之后逐页循环（加载约 4 分钟，单页约 5 分钟 @20 步）。
"""
import argparse
import os
import sys
import time
import zipfile
import io

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))

CD_ROOT = os.environ.get(
    'CD_ROOT', r'C:/Users/17003/.zcode/workspace/default/colorize_cd')
CD_REPO = os.path.join(CD_ROOT, 'colorizeDiffusion')
DEFAULT_CKPT = os.path.join(CD_ROOT, 'v2-full.safetensors')

EVAL_SIZE = 512                      # 模型工作分辨率（= eval_load_size）
LATENT = EVAL_SIZE // 8


# ------------------------------------------------------------------ 几何
def content_box(w, h, size=EVAL_SIZE):
    """复刻 `data/preprocessing.resize_with_ratio`：长边缩到 size，短边 floor。

    返回 letterbox 后**内容**在 512² 里的 (x, y, cw, ch)。
    """
    if w > h:
        cw, ch = size, int(h / w * size)
    else:
        ch, cw = size, int(w / h * size)
    return (size - cw) // 2, (size - ch) // 2, cw, ch


def unletterbox(cd512, w, h):
    """把 512² 的 letterbox 输出还原成整页尺寸。"""
    x, y, cw, ch = content_box(w, h)
    crop = Image.fromarray(cd512).crop((x, y, x + cw, y + ch))
    return np.asarray(crop.resize((w, h), Image.BICUBIC), np.uint8)


# ------------------------------------------------------------------ 模型
def check_vram(need_gib=2.5, warn_only=True):
    """开跑前查显存余量。

    踩过的坑：同一张 8GB 卡上同时有安卓模拟器和游戏时，显存被打到 7.8/8.1GB，
    驱动开始换页，**同样的单格耗时从 4.3s 涨到 52s（20 倍）**，而温度与频率都正常，
    从日志上看不出任何异常。所以必须在开跑前就提示，否则整本耗时无法预估。
    """
    import torch
    if not torch.cuda.is_available():
        print('[vram] 没有可用 CUDA 设备', flush=True)
        return 0.0
    free, total = torch.cuda.mem_get_info()
    free_gib = free / 2**30
    if free_gib < need_gib:
        msg = ('[vram] 只剩 %.2fGB / %.2fGB 可用（需要约 %.1fGB）。'
               '同卡的其他程序会占显存，显存打满后驱动换页会让单格耗时涨 20 倍。'
               '建议先关掉占用的程序（游戏/安卓模拟器）。'
               % (free_gib, total / 2**30, need_gib))
        if warn_only:
            print(msg, flush=True)
        else:
            raise SystemExit(msg)
    return free_gib


def build_model(cd_root=CD_ROOT, ckpt=DEFAULT_CKPT, verbose=True):
    """加载并半精度上卡 —— 逐条对齐已打过 7 个补丁的 inference.py。"""
    cd_repo = cd_root if os.path.exists(os.path.join(cd_root, 'inference.py')) \
        else os.path.join(cd_root, 'colorizeDiffusion')
    if not os.path.exists(os.path.join(cd_repo, 'inference.py')):
        raise SystemExit('找不到 ColorizeDiffusion 仓库：%s' % cd_repo)

    # CLIP 权重已在 pretrained_models/ 缓存（3.7GB）。不设离线时 hf_hub_download
    # 会先发 HEAD 做版本校验，代理一旦抽风就整个加载失败（实测 502 Bad Gateway）。
    os.environ.setdefault('HF_HUB_OFFLINE', '1')
    os.environ.setdefault('TRANSFORMERS_OFFLINE', '1')
    os.environ.setdefault('HF_HUB_DISABLE_TELEMETRY', '1')

    if cd_repo not in sys.path:
        sys.path.insert(0, cd_repo)
    os.chdir(cd_repo)                                  # 仓库里的相对路径（configs/）依赖 cwd
    import torch
    from util import load_config
    from refnet.util import instantiate_from_config
    import refnet.models.v2_colorizer as _v2c
    from refnet.models.trainer.trainer import ColorizerTrainer

    # 发布版缺推理用的数据准备，挂 trainer 里现成的实现
    _v2c.InferenceWrapper.log_images = ColorizerTrainer.log_images
    _v2c.InferenceWrapper.get_input = ColorizerTrainer.get_input

    t0 = time.time()
    cfg = load_config(os.path.join(cd_repo, 'configs/inference/v2-val.yaml'))
    cfg.model.params.image_size = LATENT
    model = instantiate_from_config(cfg.model).eval()
    model.p_white_bg = 0
    model.control_drop = 0.0
    model.first_stage_key = 'image'
    model.cond_stage_key = 'reference'
    model.control_key = 'control'
    model.warp_p = False
    model.switch_to_fp16()                             # 8GB 卡：先 CPU 转半精度再上卡
    model.cond_stage_model = model.cond_stage_model.to(model.half_precision_dtype)
    model.first_stage_model = model.first_stage_model.to(model.half_precision_dtype)
    model = model.cuda()
    model.init_from_ckpt(ckpt)
    model.training = False
    if verbose:
        print('[cd] 模型就绪 %.1fs  显存 %.2fGB' % (
            time.time() - t0, torch.cuda.memory_allocated() / 2**30), flush=True)
    return model


def cd_colorize(model, sketch_pil, ref_pil, steps=20, gs=5.0, seed=0,
                sampler='diffuser_dpm', scheduler='Automatic'):
    """一页 → CD 的 512² letterbox 输出（uint8 RGB）。

    sampler/scheduler 必须是 `options.py` 的默认值：`diffuser_dpm` + `Automatic`。
    （`log_images` 里写的默认 `dpm_vp` 在 k-diffusion 表里查不到，会 KeyError —— 别抄那个。）
    """
    import torch
    from data.preprocessing import resize_and_pad, resize_without_ratio, normalize

    torch.manual_seed(seed)
    ske = resize_and_pad(sketch_pil.convert('RGB'), EVAL_SIZE, EVAL_SIZE)
    batch = {
        'control': (-normalize(ske)).unsqueeze(0),
        'reference': normalize(resize_without_ratio(ref_pil.convert('RGB'), EVAL_SIZE)).unsqueeze(0),
        # image 只提供 latent 形状与 dtype，采样从噪声起步，不参与条件
        'image': normalize(resize_without_ratio(sketch_pil.convert('RGB'), EVAL_SIZE)).unsqueeze(0),
    }
    batch = {k: v.cuda().to(model.dtype) for k, v in batch.items()}

    with torch.no_grad(), torch.autocast('cuda', dtype=torch.float16):
        z, c = model.get_input(batch, bs=1)
        uc = dict(c)
        uc['context'] = [torch.zeros_like(c['context'][0])]
        _, _, H, W = z.shape
        samples = model.sample(
            cond=c, bs=1, shape=(model.channels, H, W), step=steps,
            sampler=sampler, scheduler=scheduler, uncond=uc,
            cfg_scale=gs, device=z.device, seed=seed)
        x = model.decode_first_stage(samples.to(model.first_stage_model.dtype))

    img = ((x[0].float().clamp(-1, 1) + 1) * 127.5).round().byte()
    return img.permute(1, 2, 0).cpu().numpy()


# ------------------------------------------------------------------ 合成
def colorize_panels(model, page_rgb, ref_rgb, boxes, steps=20, gs=5.0, seed=0,
                    verbose=True, on_panel=None):
    """逐格上色：每格单独喂 CD，把还原后的色度贴回整页画布。

    为什么必须逐格（`docs/评测-20261102-真黑白页首测.md`）：CD 不认识分格线，
    整页输入它会把整页当一张插图重画——换五官、加边框、连台词都重编，
    而它按自己重画的那张脸分配颜色，取色度时就与原画错位（实测出现蓝脸）。
    逐格后构型对得上，颜色归属才正确。

    返回 (整页 CD 画布, [(格子编号, 尺寸, 耗时秒), ...])。
    未覆盖区域留白（色度为 0），贴回时只保留原页亮度，不会被染色。
    """
    h, w = page_rgb.shape[:2]
    canvas = np.full((h, w, 3), 255, np.uint8)
    timings = []
    for i, (x0, y0, x1, y1) in enumerate(boxes, 1):
        crop = page_rgb[y0:y1, x0:x1]
        sketch = np.asarray(Image.fromarray(crop).convert('L').convert('RGB'), np.uint8)
        t0 = time.time()
        cd512 = cd_colorize(model, Image.fromarray(sketch), Image.fromarray(ref_rgb),
                            steps=steps, gs=gs, seed=seed)
        canvas[y0:y1, x0:x1] = unletterbox(cd512, x1 - x0, y1 - y0)
        dt = time.time() - t0
        timings.append((i, (x1 - x0, y1 - y0), dt))
        if verbose:
            print('    格%-2d %3dx%-3d %5.1fs' % (i, x1 - x0, y1 - y0, dt), flush=True)
        if on_panel:
            on_panel(i, canvas[y0:y1, x0:x1])
    return canvas, timings


def paper_bias(cd_page, page_rgb, lo=245, min_px=2000):
    """CD 把「纸」画成的色度偏置（白纸在 CD 眼里常是冷白）。

    以**原页**近白像素为取样区，取 CD 画布上这些像素的色度中位数 =
    模型给纸的固定色偏。中位数而非均值，避免少量彩色误入拉偏。
    """
    sys.path.insert(0, HERE)
    from eval_colorize import ycc_full
    y = np.asarray(Image.fromarray(page_rgb).convert('L'), np.float64)
    m = y >= lo
    if m.sum() < min_px:
        return 0.0, 0.0, 0
    _, cb, cr = ycc_full(cd_page.astype(np.float64))
    return float(np.median(cb[m])), float(np.median(cr[m])), int(m.sum())


def shift_chroma(cd_page, dcb, dcr):
    """整页色度平移，保持各自亮度不变。"""
    sys.path.insert(0, HERE)
    from eval_colorize import ycc_full
    y, cb, cr = ycc_full(cd_page.astype(np.float64))
    cb, cr = cb - dcb, cr - dcr
    r = y + 1.402 * cr * 255.0
    g = y - 0.344136 * cb * 255.0 - 0.714136 * cr * 255.0
    b = y + 1.772 * cb * 255.0
    return np.clip(np.stack([r, g, b], -1), 0, 255).astype(np.uint8)


def finalize(page_rgb, cd_page, ref_rgb, gain=True, fix_paper=True):
    """CD 色度 → 去纸偏 → keep-luma 贴回 → p75 彩度增益。返回 (图, 说明)。"""
    sys.path.insert(0, HERE)
    from eval_colorize import compose_full
    from eval_hybrid import apply_gain_pct

    note = []
    if fix_paper:
        dcb, dcr, n = paper_bias(cd_page, page_rgb)
        if n:
            cd_page = shift_chroma(cd_page, dcb, dcr)
            note.append('去纸偏(%.3f,%.3f)' % (dcb, dcr))
    comp = compose_full(page_rgb, cd_page, None)
    if not gain:
        return comp, 'compose' + (' + ' + ' '.join(note) if note else '')
    out, ratio = apply_gain_pct(comp, ref_rgb)
    note.append('增益×%.2f' % ratio)
    return out, ' + '.join(note)


# ------------------------------------------------------------------ IO
def load_rgb(p):
    return np.asarray(Image.open(p).convert('RGB'), np.uint8)


def read_book(path):
    """返回 [(页号, 名称, RGB数组)]，页号从 1 开始。"""
    z = zipfile.ZipFile(path)
    names = sorted(n for n in z.namelist()
                   if n.lower().endswith(('.jpg', '.png', '.jpeg', '.webp')))
    pages = []
    for i, n in enumerate(names):
        pages.append((i + 1, n, np.asarray(
            Image.open(io.BytesIO(z.read(n))).convert('RGB'), np.uint8)))
    return pages


def is_color_page(rgb, thresh=0.08):
    a = np.asarray(Image.fromarray(rgb).resize((160, 226)), np.float64)
    cb = (-0.168736 * a[..., 0] - 0.331264 * a[..., 1] + 0.5 * a[..., 2]) / 255.0
    cr = (0.5 * a[..., 0] - 0.418688 * a[..., 1] - 0.081312 * a[..., 2]) / 255.0
    return float((np.hypot(cb, cr) >= 0.10).mean()) > thresh


def parse_pages(spec, total):
    if spec in (None, '', 'all'):
        return list(range(1, total + 1))
    out = []
    for part in spec.split(','):
        part = part.strip()
        if '-' in part:
            a, b = part.split('-')
            out += list(range(int(a), int(b) + 1))
        elif part:
            out.append(int(part))
    return [p for p in out if 1 <= p <= total]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--page', help='单页图片路径')
    ap.add_argument('--book', help='CBZ 路径')
    ap.add_argument('--pages', default=None, help='页号，如 30-32,40 或 all（默认全部）')
    ap.add_argument('--ref', help='参考彩页路径（默认取书里第一张彩页）')
    ap.add_argument('--out', required=True)
    ap.add_argument('--steps', type=int, default=20)
    ap.add_argument('--gs', type=float, default=5.0)
    ap.add_argument('--seed', type=int, default=0)
    ap.add_argument('--no-gain', action='store_true', help='不加强度增益（对比用）')
    ap.add_argument('--no-paper-fix', action='store_true', help='不去纸偏（对比用）')
    ap.add_argument('--dump-cd', action='store_true', help='额外保存 CD 原始输出（取证）')
    ap.add_argument('--panels', action='store_true', help='逐格上色（推荐：整页输入会被模型重画）')
    ap.add_argument('--panel-debug', action='store_true', help='保存分格框调试图')
    ap.add_argument('--strict-vram', action='store_true', help='显存不足直接退出（批处理用）')
    ap.add_argument('--cd-root', default=CD_ROOT)
    ap.add_argument('--ckpt', default=DEFAULT_CKPT)
    args = ap.parse_args()

    if not args.page and not args.book:
        ap.error('必须给 --page 或 --book')
    # ★ build_model 里会 chdir 到 CD 仓库（它的 configs 用相对路径），
    #   所以所有用户给的路径必须在 chdir 之前就绝对化
    args.out = os.path.abspath(args.out)
    for k in ('page', 'book', 'ref', 'ckpt', 'cd_root'):
        v = getattr(args, k)
        if v:
            setattr(args, k, os.path.abspath(v))
    os.makedirs(args.out, exist_ok=True)

    # ---- 准备页面列表 ----
    if args.book:
        pages = read_book(args.book)
        total = len(pages)
        if args.ref:
            ref_rgb = load_rgb(args.ref)
            ref_desc = args.ref
        else:
            cand = [(i, n, a) for i, n, a in pages if is_color_page(a)]
            if not cand:
                print('!! 这本书里没找到彩页，必须用 --ref 指定参考图')
                return 2
            ref_rgb = cand[0][2]
            ref_desc = '书内第%d页（自动）' % cand[0][0]
        todo = [(p, n, a) for p, n, a in pages if p in set(parse_pages(args.pages, total))]
    else:
        page_rgb = load_rgb(args.page)
        if not args.ref:
            ap.error('单页模式必须给 --ref')
        ref_rgb = load_rgb(args.ref)
        ref_desc = args.ref
        todo = [(0, os.path.basename(args.page), page_rgb)]

    print('参考彩页: %s %dx%d' % (ref_desc, ref_rgb.shape[1], ref_rgb.shape[0]))
    print('待上色 %d 页，steps=%d cfg=%.1f' % (len(todo), args.steps, args.gs), flush=True)

    check_vram(warn_only=not args.strict_vram)
    model = build_model(args.cd_root, args.ckpt)

    stem = os.path.splitext(os.path.basename(args.book or args.page))[0]
    ok = 0
    for pno, name, page_rgb in todo:
        dst = os.path.join(args.out, '%s_p%03d.png' % (stem, pno))
        if os.path.exists(dst):
            print('  跳过（已存在）%s' % os.path.basename(dst), flush=True)
            ok += 1
            continue
        t0 = time.time()
        if args.panels:
            from panel_split import find_panels, draw_debug
            boxes = find_panels(page_rgb)
            if not boxes:
                print('  !! 没切出格子，退回整页模式', flush=True)
                boxes = [(0, 0, page_rgb.shape[1], page_rgb.shape[0])]
            if args.panel_debug:
                draw_debug(page_rgb, boxes,
                           os.path.join(args.out, '%s_p%03d_panels.png' % (stem, pno)))
            print('  页%-3d 分格 %d 个' % (pno, len(boxes)), flush=True)
            cd_page, timings = colorize_panels(
                model, page_rgb, ref_rgb, boxes, steps=args.steps, gs=args.gs, seed=args.seed)
            t_cd = time.time() - t0
        else:
            sketch = np.asarray(Image.fromarray(page_rgb).convert('L').convert('RGB'), np.uint8)
            cd = cd_colorize(model, Image.fromarray(sketch), Image.fromarray(ref_rgb),
                             steps=args.steps, gs=args.gs, seed=args.seed)
            t_cd = time.time() - t0
            h, w = page_rgb.shape[:2]
            cd_page = unletterbox(cd, w, h)
        out, note = finalize(page_rgb, cd_page, ref_rgb, gain=not args.no_gain,
                             fix_paper=not args.no_paper_fix)
        Image.fromarray(out).save(dst)
        if args.dump_cd:
            Image.fromarray(cd_page).save(
                os.path.join(args.out, '%s_p%03d_cdonly.png' % (stem, pno)))
        print('  页%-3d %5.1fs  %s  → %s' % (pno, t_cd, note, os.path.basename(dst)), flush=True)
        ok += 1

    print('完成 %d 页 → %s' % (ok, args.out))
    return 0


if __name__ == '__main__':
    sys.exit(main())
