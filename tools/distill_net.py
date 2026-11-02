# -*- coding: utf-8 -*-
"""学生网：把「现有 61MB 管线的错色」改成「CD 串联的对色」。

设计约束（来自实测，不是猜的）：
  · 覆盖率不是问题（教师有色区里学生仅 5% 完全无色）→ 不必从零学上色
  · 正确率是问题（已上色像素仅 34% 色相在 60° 内）→ 要学空间纠色
  · 全局色相偏移逐页不同（-84°~+148°）→ 一个全局旋转救不了
  ⇒ 残差学习：out = old + Δ，网络只学「哪块该改成什么」

输入 6 通道：gray(1) + old_cbcr(2) + ref_thumb(3)
输出 2 通道：Δcb, Δcr
"""
import torch
import torch.nn as nn
import torch.nn.functional as F


def gn(c):
    # 分组数要能整除通道数；手机上 GroupNorm 比 BatchNorm 稳（batch=1）
    for g in (8, 4, 2, 1):
        if c % g == 0:
            return nn.GroupNorm(g, c)
    return nn.GroupNorm(1, c)


class ConvBlock(nn.Module):
    def __init__(self, cin, cout, stride=1):
        super().__init__()
        self.c1 = nn.Conv2d(cin, cout, 3, stride, 1)
        self.n1 = gn(cout)
        self.c2 = nn.Conv2d(cout, cout, 3, 1, 1)
        self.n2 = gn(cout)
        self.skip = None
        if stride != 1 or cin != cout:
            self.skip = nn.Sequential(nn.Conv2d(cin, cout, 1, stride), gn(cout))

    def forward(self, x):
        y = F.gelu(self.n1(self.c1(x)))
        y = self.n2(self.c2(y))
        s = x if self.skip is None else self.skip(x)
        return F.gelu(y + s)


class ColorFixer(nn.Module):
    """约 0.57M 参数 → fp16 1.1MB / int8 0.6MB。"""

    def __init__(self, base=32):
        super().__init__()
        b = base
        self.inc = ConvBlock(6, b)
        self.d1 = ConvBlock(b, b * 2, stride=2)          # /2
        self.d2 = ConvBlock(b * 2, b * 3, stride=2)      # /4
        self.bot = ConvBlock(b * 3, b * 4, stride=2)     # /8
        self.u2 = nn.ConvTranspose2d(b * 4, b * 3, 4, 2, 1)
        self.m2 = ConvBlock(b * 3 + b * 3, b * 3)
        self.u1 = nn.ConvTranspose2d(b * 3, b * 2, 4, 2, 1)
        self.m1 = ConvBlock(b * 2 + b * 2, b * 2)
        self.u0 = nn.ConvTranspose2d(b * 2, b, 4, 2, 1)
        self.m0 = ConvBlock(b + b, b)
        self.head = nn.Conv2d(b, 2, 3, 1, 1)
        nn.init.zeros_(self.head.weight)
        nn.init.zeros_(self.head.bias)   # 初始 Δ=0，起点就是旧色度

    def forward(self, gray, old, ref):
        """gray: (B,1,H,W) old: (B,2,H,W) ref: (B,3,h,w) → (B,2,H,W) 新色度。"""
        H, W = gray.shape[-2:]
        # 漫画页边长常是奇数（1135），三次 stride2 后会差 1 像素，先 pad 到 8 的倍数
        ph, pw = (-H) % 8, (-W) % 8
        if ph or pw:
            gray = F.pad(gray, (0, pw, 0, ph), mode='replicate')
            old = F.pad(old, (0, pw, 0, ph), mode='replicate')
        hh, ww = gray.shape[-2:]
        r = F.interpolate(ref, size=(hh, ww), mode='bilinear', align_corners=False)
        x = torch.cat([gray, old, r], 1)
        e0 = self.inc(x)
        e1 = self.d1(e0)
        e2 = self.d2(e1)
        b = self.bot(e2)
        y = self.m2(torch.cat([self.u2(b), e2], 1))
        y = self.m1(torch.cat([self.u1(y), e1], 1))
        y = self.m0(torch.cat([self.u0(y), e0], 1))
        delta = self.head(y)
        out = old + delta
        return out[..., :H, :W] if (ph or pw) else out


def n_params(m):
    return sum(p.numel() for p in m.parameters())


if __name__ == '__main__':
    m = ColorFixer()
    x = torch.randn(1, 1, 256, 256)
    o = torch.randn(1, 2, 256, 256) * 0.05
    r = torch.rand(1, 3, 64, 64)
    y = m(x, o, r)
    print('参数量 %.3f M  → fp16 %.2f MB / int8 %.2f MB'
          % (n_params(m) / 1e6, n_params(m) * 2 / 2**20, n_params(m) / 2**20))
    print('输出', tuple(y.shape), ' 与 old 的最大偏差 %.4f（应为 0，头部零初始化）'
          % (y - o).abs().max().item())
