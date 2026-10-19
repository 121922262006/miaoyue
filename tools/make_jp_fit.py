# -*- coding: utf-8 -*-
"""生成「文字不溢出气泡」的日文测试包（真机/模拟器 OCR 实测用）。

与 make_jp_clean3.py 的区别（那个版本的文字会横跨气泡边界）：
    旧版固定字号 64 + 按 14 字硬切行，14 字 × 64px ≈ 896px 直接冲出一个
    480px 宽的气泡 —— 实测截图里「また負けた…くやしい。」横跨气泡边缘。
    真实漫画的台词是**完整落在气泡内**的，素材不真实，OCR 测出来的错
    就分不清是"模型不行"还是"素材不像漫画"。

本版做三件事：
    1. 按像素宽度换行（日文无空格，逐字累加，不硬切）
    2. 字号在**椭圆内接矩形**里自适应（内接矩形 ≈ 外接框 / √2），
       从 60 往下试，取能完整放下的最大字号
    3. 气泡尺寸反过来跟着文字走，但受"最大框"约束，保证三个气泡不重叠

用法: python make_jp_fit.py <输出 cbz 路径>
"""
import sys
import zipfile
import io
from PIL import Image, ImageDraw, ImageFont

W, H = 1200, 1800

# 每页 3 句，取自 tools/ab_bench.py 的题库（已离线 A/B 过），
# 覆盖：专有名词、口语省略、拟声词、固定搭配。
PAGES = [
    ['佐藤さん、ちょっと来てくれないか。', 'おはよう。どこへ行くの？', 'それはひみつだよ。'],
    ['また負けた…くやしい。', '練習すれば勝てるようになるよ。', 'まずい、見つかった。'],
    ['ドドドド…', '必勝だ！', '今日はいい天気だね。'],
]

# 每个气泡的"最大外接框"（x, y, w, h）。气泡实际尺寸会缩到这个框以内，
# 三个框互不重叠，这样自适应尺寸也不会撞在一起。
SLOTS = [
    (600, 140, 580, 400),
    (40, 620, 600, 400),
    (560, 1110, 580, 400),
]

# 椭圆内接矩形的比例：外接框 / √2 ≈ 0.707。再乘 0.92 留一点内边距，
# 免得文字贴着气泡弧线（真实漫画也有留白）。
INNER_RATIO = 0.707 * 0.92

# 日文禁则：这些字符不能出现在行首（会粘到前一个字上）。
# 少了这条，「ちょっと」会被切成「ち / ょっと」——一眼假。
NO_LINE_START = set('っゃゅょぁぃぅぇぉゎー、。！？…，」』）・')
# 这些不能出现在行尾（会粘到后一个字上）。
NO_LINE_END = set('「『（')
# 断行优先级：先在这些标点后断，其次在助词后断。
PHRASE_END = set('、。！？…，')
PARTICLES = set('はがをにでともへのやかねよなさ')


def _is_kanji(ch):
    return '\u4e00' <= ch <= '\u9fff'


def font(size):
    for p in (r'C:\Windows\Fonts\msgothic.ttc', r'C:\Windows\Fonts\msmincho.ttc'):
        try:
            return ImageFont.truetype(p, size)
        except Exception:
            continue
    raise SystemExit('找不到日文字体（msgothic.ttc）')


def _units(text):
    """切成不可再分的最小单元：禁则字符粘到前一个字上。"""
    out = []
    for ch in text:
        if out and (ch in NO_LINE_START or out[-1][-1] in NO_LINE_END):
            out[-1] += ch
        else:
            out.append(ch)
    return out


def wrap_by_width(d, text, f, max_w):
    """按像素宽度换行，带禁则处理（不把 っ/ゃ/ー 甩到行首）。"""
    lines, cur = [], ''
    for u in _units(text):
        if d.textlength(cur + u, font=f) <= max_w:
            cur += u
        else:
            if cur:
                lines.append(cur)
            cur = u
    if cur:
        lines.append(cur)
    return lines


def smart_wrap(d, text, f, max_w):
    """优先在标点/助词后断行；放不下再退化成逐字断。

    真实漫画的换行是按文节来的，硬按字数切会切出「佐藤さん、ち / ょっと」
    这种一眼假的排版，而素材越假、OCR 测出来的结论越不可信。
    """
    # ① 按标点切短语（标点跟着前一段）
    phrases, cur = [], ''
    for ch in text:
        cur += ch
        if ch in PHRASE_END:
            phrases.append(cur)
            cur = ''
    if cur:
        phrases.append(cur)

    lines = []
    for ph in phrases:
        if d.textlength(ph, font=f) <= max_w:
            # 整个短语能放一行：能塞进当前行就塞，否则另起一行
            if lines and d.textlength(lines[-1] + ph, font=f) <= max_w:
                lines[-1] += ph
            else:
                lines.append(ph)
            continue
        # 短语太长：先试在助词后断，还不行就逐字断
        rest = ph
        while rest:
            # 找能放下的最长前缀，且断点尽量落在助词后
            cut = len(rest)
            while cut > 1 and d.textlength(rest[:cut], font=f) > max_w:
                cut -= 1
            best = cut
            # 断点优先级：① 汉字串的起点（前一字是假名、本字是汉字 = 真正的词边界）
            #             ② 前一个字是助词
            # 注意①必须判断「前一字不是汉字」，否则「天気」会被拆成「天 / 気」、
            # 「勝負」拆成「勝 / 負」—— 汉字复合词从中间断，一眼假。
            for i in range(cut, max(1, cut - 8), -1):
                if i < len(rest) and _is_kanji(rest[i]) and not _is_kanji(rest[i - 1]):
                    best = i
                    break
                if rest[i - 1] in PARTICLES:
                    best = i
                    break
            head, rest = rest[:best], rest[best:]
            if lines and d.textlength(lines[-1] + head, font=f) <= max_w:
                lines[-1] += head
            else:
                lines.append(head)

    # 收尾：整行只剩标点的（典型是「。」「？」被挤出来）粘回上一行。
    # 宁可让那行超宽一点点（气泡尺寸是按最宽行反推的，会自动跟着变宽），
    # 也不能让一个句号孤零零占一行 —— 真实漫画里绝不会这么排。
    merged = []
    for ln in lines:
        if merged and ln and all(c in NO_LINE_START for c in ln):
            merged[-1] += ln
        else:
            merged.append(ln)
    return merged or [text]


def plan_bubble(d, text, max_bw, max_bh, size_pref=60, size_min=32):
    """在最大框内找一个能完整放下 text 的最大字号。

    返回 (font, lines, line_h, bw, bh)。bw/bh 是按文字反推的气泡尺寸。
    """
    for size in range(size_pref, size_min - 1, -2):
        f = font(size)
        line_h = round(size * 1.28)
        inner_w = max_bw * INNER_RATIO
        inner_h = max_bh * INNER_RATIO
        lines = smart_wrap(d, text, f, inner_w)
        if len(lines) * line_h > inner_h:
            continue
        widest = max(d.textlength(l, font=f) for l in lines)
        # 内接矩形反推外接框（除以 INNER_RATIO）
        bw = widest / INNER_RATIO
        bh = len(lines) * line_h / INNER_RATIO
        if bw <= max_bw and bh <= max_bh:
            return f, lines, line_h, int(bw), int(bh)
    # 兜底：最小字号硬排（正常不会走到这里）
    f = font(size_min)
    line_h = round(size_min * 1.28)
    lines = smart_wrap(d, text, f, max_bw * INNER_RATIO)
    return f, lines, line_h, max_bw, max_bh


def render(texts):
    im = Image.new('RGB', (W, H), 'white')
    d = ImageDraw.Draw(im)
    d.rectangle([8, 8, W - 8, H - 8], outline='black', width=6)

    for (sx, sy, sw, sh), t in zip(SLOTS, texts):
        f, lines, line_h, bw, bh = plan_bubble(d, t, sw, sh)
        # 气泡在槽位内居中
        bx = sx + (sw - bw) // 2
        by = sy + (sh - bh) // 2
        d.ellipse([bx, by, bx + bw, by + bh], fill='white', outline='black', width=5)

        # 文字块整体在气泡中心垂直居中
        cy = by + bh / 2 - len(lines) * line_h / 2
        for ln in lines:
            tw = d.textlength(ln, font=f)
            d.text((bx + bw / 2 - tw / 2, cy), ln, font=f, fill='black')
            cy += line_h

    buf = io.BytesIO()
    im.save(buf, 'JPEG', quality=92)
    return buf.getvalue()


def main(out):
    with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
        for i, texts in enumerate(PAGES):
            z.writestr('%03d.jpg' % i, render(texts))
    print('wrote', out)


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else 'jp_fit.cbz')
