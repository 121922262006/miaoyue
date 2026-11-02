# -*- coding: utf-8 -*-
"""训练纠色学生网：把现有管线的错色修正到 CD 串联的对色。

关键取舍：
  · 按页划分 train/val，绝不按 patch 划分（同页 patch 高度相关，会虚高）
  · 损失里给「纸张区」单列一项重罚 —— 上色最讨人厌的失败就是白纸被染色
  · 加彩度下界损失 —— 否则网络会靠「塌缩到灰」来降低色相误差
  · 评测口径与 eval_colorize 完全一致（60° 内占比 / 彩度比 / 渗色）
"""
import os, sys, glob, math, time, argparse
import numpy as np
import torch
import torch.nn.functional as F
from torch.utils.data import Dataset, DataLoader

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)
from distill_net import ColorFixer, n_params


# ----------------------------------------------------------------- 数据
class PageDS(Dataset):
    def __init__(self, files, patch=256, per_page=8):
        self.files = files
        self.patch = patch
        self.per_page = per_page

    def __len__(self):
        return len(self.files) * self.per_page

    def __getitem__(self, i):
        f = self.files[i // self.per_page]
        d = np.load(f, allow_pickle=True)
        gray = d['gray'].astype(np.float32) / 255.0
        old = d['old'].astype(np.float32)
        tgt = d['tgt'].astype(np.float32)
        ref = d['ref'].astype(np.float32) / 255.0
        H, W = gray.shape
        p = self.patch
        if H < p or W < p:
            pad = max(p - H, p - W)
            gray = np.pad(gray, ((0, pad), (0, pad)), mode='edge')
            old = np.pad(old, ((0, pad), (0, pad), (0, 0)), mode='edge')
            tgt = np.pad(tgt, ((0, pad), (0, pad), (0, 0)), mode='edge')
            H, W = gray.shape
        y = np.random.randint(0, H - p + 1)
        x = np.random.randint(0, W - p + 1)
        g = gray[y:y + p, x:x + p][None]
        o = old[y:y + p, x:x + p].transpose(2, 0, 1)
        t = tgt[y:y + p, x:x + p].transpose(2, 0, 1)
        r = np.transpose(ref, (2, 0, 1))
        if np.random.rand() < 0.5:                       # 翻转增强
            g = g[:, :, ::-1].copy(); o = o[:, :, ::-1].copy(); t = t[:, :, ::-1].copy()
        return (torch.from_numpy(g), torch.from_numpy(o),
                torch.from_numpy(r), torch.from_numpy(t))


class FullPage:
    """整页推理用。"""
    def __init__(self, f):
        d = np.load(f, allow_pickle=True)
        self.gray = d['gray'].astype(np.float32) / 255.0
        self.old = d['old'].astype(np.float32).transpose(2, 0, 1)
        self.tgt = d['tgt'].astype(np.float32).transpose(2, 0, 1)
        self.ref = (d['ref'].astype(np.float32) / 255.0).transpose(2, 0, 1)
        self.name = os.path.basename(f)


# ----------------------------------------------------------------- 损失
def smoothstep(e0, e1, x):
    t = ((x - e0) / max(e1 - e0, 1e-6)).clamp(0, 1)
    return t * t * (3 - 2 * t)


_ANCHORS = None


def hue_anchors(nb, dev):
    """色相圆上均匀分布的 nb 个锚点方向 (2, nb)。"""
    global _ANCHORS
    key = (nb, str(dev))
    if _ANCHORS is None or _ANCHORS[0] != key:
        ang = torch.arange(nb, dtype=torch.float32, device=dev) * (2 * math.pi / nb)
        _ANCHORS = (key, torch.stack([torch.cos(ang), torch.sin(ang)]))
    return _ANCHORS[1]


def block_hue_hist(cbcr, ch, nb=6, bs=32):
    """块级色相直方图（块内归一化）。

    为什么必须有它：像素级 L1 + 余弦损失在多模态目标下会塌缩成「全页平均色」——
    实测学生色相圆方差 0.012~0.031（≈单色），而教师是 0.115~0.373。
    块级直方图强制「这块里各颜色的占比」与教师一致，网络无法靠单色糊过去。
    """
    u = cbcr / (ch + 1e-4)
    a = hue_anchors(nb, cbcr.device)
    resp = torch.einsum('bchw,cn->bnhw', u, a).clamp(min=0) ** 3
    resp = resp * ch
    h = F.avg_pool2d(resp, bs, bs, ceil_mode=False)
    s = h.sum(1, keepdim=True) + 1e-6
    return h / s


def block_hue_vec(cbcr, ch, bs=32):
    """块级色相向量（彩度加权），直接约束「这块的平均色相方向」。"""
    v = cbcr * ch
    return F.avg_pool2d(v, bs, bs, ceil_mode=False)


def rarity_weight(u_t, ch_t, nb=6, cap=8.0):
    """教师里少见的颜色给更高权重。

    实测：教师的蓝调占比压倒性（p13 发散度仅 0.115），网络只要整页输出蓝
    就能把整体损失压得很低，肤色/木色这些少数派被淹没 —— 结果是「全页单色」。
    按色相占比取倒数加权，强迫网络必须也学会少数派。
    """
    a = hue_anchors(nb, u_t.device)
    resp = torch.einsum('bchw,cn->bnhw', u_t, a).clamp(min=0) ** 4
    resp = resp * ch_t
    freq = resp.sum((2, 3), keepdim=True)
    freq = freq / freq.sum(1, keepdim=True).clamp(min=1e-6)
    wv = resp * (1.0 / (freq + 0.02))
    wv = wv.sum(1, keepdim=True) / resp.sum(1, keepdim=True).clamp(min=1e-6)
    return wv.clamp(max=cap)


def loss_fn(pred, tgt, gray):
    ch_t = torch.sqrt((tgt ** 2).sum(1, keepdim=True) + 1e-12)
    ch_p = torch.sqrt((pred ** 2).sum(1, keepdim=True) + 1e-12)

    # 权重：教师越有颜色，越要改对；纸区单独重罚
    w = 0.2 + 1.8 * smoothstep(0.02, 0.12, ch_t)
    paper = (gray > 0.90) & (ch_t < 0.02)
    w = torch.where(paper, 3.0, w)
    # 稀有度加权：少数派颜色不许被淹没
    rw = rarity_weight(tgt / (ch_t + 1e-4), ch_t)
    w = w * rw

    l_l1 = (w * (pred - tgt).abs()).mean()

    # 色相：用单位向量余弦（1-cosθ），不用 atan2。
    # atan2 在 (0,0) 处梯度是 NaN —— 纸区色度精确为 0，第一步就会把全部参数污染成 NaN。
    u_p = pred / (ch_p + 1e-4)
    u_t = tgt / (ch_t + 1e-4)
    cos = (u_p * u_t).sum(1, keepdim=True)
    m = (ch_t > 0.06).float()
    wts = m * ch_t
    l_hue = ((1.0 - cos) * wts).sum() / wts.sum().clamp(min=1e-6)

    # 块级色相分布 + 块级平均色相：反塌缩主力
    l_hist = (block_hue_hist(pred, ch_p) - block_hue_hist(tgt, ch_t)).abs().mean()
    vp, vt = block_hue_vec(pred, ch_p), block_hue_vec(tgt, ch_t)
    np_ = torch.sqrt((vp ** 2).sum(1, keepdim=True) + 1e-12)
    nt_ = torch.sqrt((vt ** 2).sum(1, keepdim=True) + 1e-12)
    blocos = (vp / np_ * (vt / nt_)).sum(1, keepdim=True)
    # 门限要按「块内平均色度向量」的量级定：32×32 块里彩度 0.1 时
    # avg_pool 后的 |v| 只有 ~0.01。之前写 0.02 把所有块都排除了，
    # 这个损失恒等于 0，整轮训练等于没开 —— 日志里 bvec 一直是 0.0000。
    lb = (torch.sqrt((vt ** 2).sum(1, keepdim=True)) > 2e-3).float()
    l_bvec = ((1.0 - blocos) * lb).sum() / lb.sum().clamp(min=1.0)

    # 彩度下界：不许靠变灰来降误差
    l_sat = (F.relu(ch_t * 0.85 - ch_p) * m).sum() / m.sum().clamp(min=1.0)
    # 彩度上界：不许靠变艳去骗色相指标（实测曾放大到 ×2.0）
    l_ceil = (F.relu(ch_p - ch_t * 1.15 - 0.01) * m).sum() / m.sum().clamp(min=1.0)

    # 纸区残留：宁可贵，别把白纸涂脏
    l_paper = (ch_p * paper.float()).sum() / paper.float().sum().clamp(min=1.0)

    # bvec 才是真正的「空间位置 → 颜色」约束；hist 能被块内单色作弊，权重调低
    loss = (0.5 * l_l1 + 0.30 * l_hue + 1.5 * l_hist + 3.0 * l_bvec
            + 1.0 * l_sat + 1.0 * l_ceil + 0.8 * l_paper)
    return loss, dict(l1=float(l_l1.detach()), hue=float(l_hue.detach()),
                      hist=float(l_hist.detach()), bvec=float(l_bvec.detach()),
                      sat=float(l_sat.detach()), ceil=float(l_ceil.detach()),
                      paper=float(l_paper.detach()))


# ----------------------------------------------------------------- 评测
def np_block_hist(cb, cr, ch, nb=6, bs=32):
    """numpy 版块级色相直方图，用于评测（与损失里的 torch 版同口径）。"""
    H, W = ch.shape
    hb, wb = H // bs, W // bs
    if hb < 1 or wb < 1:
        return None
    ux, uy = cb / (ch + 1e-4), cr / (ch + 1e-4)
    ang = np.arange(nb) * 2 * np.pi / nb
    resp = np.maximum(ux[None] * np.cos(ang)[:, None, None]
                      + uy[None] * np.sin(ang)[:, None, None], 0) ** 3
    resp = resp * ch[None]
    r = resp[:, :hb * bs, :wb * bs].reshape(nb, hb, bs, wb, bs).sum((2, 4))
    s = r.sum(0, keepdims=True) + 1e-6
    return r / s


def evaluate(model, files, dev, stride=None):
    """整页推理 + 与教师比对。返回平均指标。"""
    model.eval()
    rows = []
    with torch.no_grad():
        for f in files:
            pg = FullPage(f)
            g = torch.from_numpy(pg.gray)[None, None].to(dev)
            o = torch.from_numpy(pg.old)[None].to(dev)
            r = torch.from_numpy(pg.ref)[None].to(dev)
            pred = model(g, o, r)
            pb, ob, tb = pred.cpu().numpy()[0], pg.old, pg.tgt
            ch_t = np.hypot(tb[0], tb[1])
            ch_p = np.hypot(pb[0], pb[1])
            ch_o = np.hypot(ob[0], ob[1])
            # 评判区：教师有色、原页不是纸
            m = (ch_t > 0.08) & (pg.gray > 0.10)
            if m.sum() < 2000:
                continue
            ap = np.arctan2(pb[1][m], pb[0][m])
            at = np.arctan2(tb[1][m], tb[0][m])
            dh = np.degrees(np.abs(np.angle(np.exp(1j * (ap - at)))))
            ao = np.arctan2(ob[1][m], ob[0][m])
            dho = np.degrees(np.abs(np.angle(np.exp(1j * (ao - at)))))
            paper = (pg.gray > 0.90) & (ch_t < 0.02)
            bleed_p = float(ch_p[paper].mean()) if paper.sum() > 100 else 0.0
            bleed_o = float(ch_o[paper].mean()) if paper.sum() > 100 else 0.0
            # 色相发散度（1-R）：0=全页单色，越大越多样。塌缩的照妖镜
            def div(cb, cr, ch):
                mm = ch > 0.06
                if mm.sum() < 500:
                    return float('nan')
                a = np.arctan2(cr[mm], cb[mm])
                return float(1 - np.hypot(np.cos(a).mean(), np.sin(a).mean()))

            hp = np_block_hist(pb[0], pb[1], ch_p)
            ht = np_block_hist(tb[0], tb[1], ch_t)
            ho = np_block_hist(ob[0], ob[1], ch_o)
            hist_p = float(np.abs(hp - ht).mean()) if hp is not None else float('nan')
            hist_o = float(np.abs(ho - ht).mean()) if ho is not None else float('nan')

            rows.append(dict(
                name=pg.name,
                w60_p=float((dh <= 60).mean() * 100), w60_o=float((dho <= 60).mean() * 100),
                w30_p=float((dh <= 30).mean() * 100), w30_o=float((dho <= 30).mean() * 100),
                med_p=float(np.median(dh)), med_o=float(np.median(dho)),
                sat_p=float(ch_p[m].mean() / max(ch_t[m].mean(), 1e-9)),
                sat_o=float(ch_o[m].mean() / max(ch_t[m].mean(), 1e-9)),
                bleed_p=bleed_p, bleed_o=bleed_o,
                div_p=div(pb[0], pb[1], ch_p), div_o=div(ob[0], ob[1], ch_o),
                div_t=div(tb[0], tb[1], ch_t),
                hist_p=hist_p, hist_o=hist_o,
            ))
    if not rows:
        return None
    agg = {k: float(np.mean([r[k] for r in rows])) for k in rows[0] if k != 'name'}
    return agg, rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--ds', default=r'C:/Users/17003/AppData/Local/Temp/cr/ds')
    ap.add_argument('--epochs', type=int, default=120)
    ap.add_argument('--patch', type=int, default=256)
    ap.add_argument('--batch', type=int, default=8)
    ap.add_argument('--lr', type=float, default=3e-4)
    ap.add_argument('--per-page', type=int, default=6)
    ap.add_argument('--val-from', type=int, default=48, help='页号 ≥ 此值做验证')
    ap.add_argument('--out', default=r'C:/Users/17003/AppData/Local/Temp/cr/ckpt')
    ap.add_argument('--base', type=int, default=32)
    args = ap.parse_args()

    files = sorted(glob.glob(os.path.join(args.ds, '*.npz')))
    if len(files) < 6:
        raise SystemExit('数据太少（%d 页）。先跑 distill_data.py' % len(files))

    def pno(f):
        return int(os.path.basename(f)[1:4])

    train = [f for f in files if pno(f) < args.val_from]
    val = [f for f in files if pno(f) >= args.val_from]
    if len(val) < 2:
        k = max(2, len(files) // 5)
        train, val = files[:-k], files[-k:]
    print('训练 %d 页 / 验证 %d 页' % (len(train), len(val)))
    print('验证页: %s' % ', '.join(os.path.basename(v) for v in val))

    dev = 'cuda' if torch.cuda.is_available() else 'cpu'
    model = ColorFixer(args.base).to(dev)
    print('学生网 %.3fM 参数，设备 %s' % (n_params(model) / 1e6, dev))

    ds = PageDS(train, args.patch, args.per_page)
    dl = DataLoader(ds, batch_size=args.batch, shuffle=True, num_workers=0, drop_last=True)
    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=1e-4)
    sched = torch.optim.lr_scheduler.CosineAnnealingLR(opt, args.epochs)

    os.makedirs(args.out, exist_ok=True)
    base_eval = None
    best = None
    for ep in range(1, args.epochs + 1):
        model.train()
        t0 = time.time()
        agg = {}
        for g, o, r, t in dl:
            g, o, r, t = g.to(dev), o.to(dev), r.to(dev), t.to(dev)
            pred = model(g, o, r)
            loss, parts = loss_fn(pred, t, g)
            opt.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            for k, v in parts.items():
                agg[k] = agg.get(k, 0) + v
        sched.step()
        n = max(len(dl), 1)
        if ep % 10 == 0 or ep == 1:
            ev = evaluate(model, val, dev)
            line = ('ep%3d  l1 %.4f hue %.3f hist %.4f bvec %.4f sat %.4f ceil %.4f paper %.4f (%.0fs)'
                    % (ep, agg['l1'] / n, agg['hue'] / n, agg.get('hist', 0) / n,
                       agg.get('bvec', 0) / n, agg['sat'] / n, agg.get('ceil', 0) / n,
                       agg['paper'] / n, time.time() - t0))
            if ev:
                a = ev[0]
                if base_eval is None:
                    base_eval = a
                line += ('  | 验证 hist %.4f(基线 %.4f) 60°内 %5.1f%%(基线 %5.1f%%) '
                         '彩度×%.2f 渗色 %.3f 发散 %.3f(教师 %.3f)'
                         % (a['hist_p'], base_eval['hist_o'], a['w60_p'], base_eval['w60_o'],
                            a['sat_p'], a['bleed_p'], a['div_p'], a['div_t']))
                # 主指标用块级色相分布距离（hist）：它无法用「全页单色」作弊。
                # 60° 内占比只在冷调书里会被主导色相灌水，仅作参考。
                score = (-500 * a['hist_p']
                         - 60 * max(0.0, a['div_t'] * 0.85 - a['div_p'])
                         - 40 * a['bleed_p']
                         - 30 * max(0.0, a['sat_p'] - 1.25))
                if best is None or score > best[0]:
                    best = (score, ep, a)
                    torch.save(dict(model=model.state_dict(), base=args.base, eval=a, ep=ep),
                               os.path.join(args.out, 'best.pt'))
                    line += '  ★'
            print(line, flush=True)

    torch.save(dict(model=model.state_dict(), base=args.base, ep=args.epochs),
               os.path.join(args.out, 'last.pt'))
    if best:
        print('\n最佳 ep%d：60°内 %.1f%%（基线 %.1f%%）彩度比 %.2f（基线 %.2f）渗色 %.4f（基线 %.4f）'
              % (best[1], best[2]['w60_p'], base_eval['w60_o'], best[2]['sat_p'],
                 base_eval['sat_o'], best[2]['bleed_p'], base_eval['bleed_o']))
        print('存档 → %s/best.pt' % args.out)
    ev = evaluate(model, val, dev)
    if ev:
        print('\n逐页（学生 vs 基线）：')
        for r in ev[1]:
            print('  %-10s 60°内 %5.1f%% ← %5.1f%%   中位 %5.1f° ← %5.1f°   彩度 %.2f ← %.2f'
                  % (r['name'], r['w60_p'], r['w60_o'], r['med_p'], r['med_o'], r['sat_p'], r['sat_o']))


if __name__ == '__main__':
    main()
