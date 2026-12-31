package com.dsh.comic.novel

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.LineHeightSpan
import android.text.style.UnderlineSpan

/**
 * 小说分页纯逻辑（左右翻页模式用 `StaticLayout` 切页）+ 阅读配色。
 *
 * 进度口径是「章节索引 + 章内字符偏移」，因此分页只产出「每页起始字符偏移」；
 * 改字号/行距/尺寸后重新分页，用当前字符偏移反查新页码即可保持位置不丢。
 */
object NovelPaging {

    data class Config(
        val widthPx: Int,
        val heightPx: Int,
        val paddingPx: Int,
        val textSizePx: Float,
        val lineSpacingMultiplier: Float,
        val paraGapPx: Int,
        /**
         * 正文颜色（v0.13.464 补）。
         *
         * 原来 [paintOf] 把颜色写死成黑色，翻页模式 `NovelPageView` 又从没用过 `colors.text` ——
         * 夜间 / 夜间背景档下是黑字压黑底，正文几乎不可读（MuMu 实机截图证实）。
         * 默认黑字保持既有单测与调用兼容；阅读页在 `NovelPageView.loadChapter` 里用当前配色覆盖。
         */
        val textColor: Int = 0xFF000000.toInt(),
        /** 横向内边距（R55 / D-02）：<0 时沿用 [paddingPx]；设置「内容宽度」后由调用方算居中留白。 */
        val paddingHPx: Int = -1,
        /** 正文字体（R55 / D-02）：默认衬线保持既有观感，设置里可切系统默认 / 无衬线。 */
        val typeface: Typeface = Typeface.SERIF,
        /** 字重（R55 / D-02）：true 时在 [typeface] 基础上加粗。 */
        val bold: Boolean = false,
        /** 隐藏空行（R55 / D-02）：空行行高压 0，只影响显示不改字符下标。 */
        val collapseBlank: Boolean = false,
        /** 双栏（R55 / D-02）：仅翻页模式、由调用方结合宽度决定。 */
        val twoColumn: Boolean = false,
        /** 双栏栏间距（px）。 */
        val gutterPx: Int = 0,
        /** 书内标注样式区间（R57 / D-04）：翻页模式由 [buildLayout] 叠加到底层文本 Span 上。 */
        val marks: List<AnnotationMark> = emptyList(),
        /** 对白引号配对高亮（R62 / D-06）：关闭时与旧渲染完全一致（不加任何 Span）。 */
        val dialogue: Boolean = false,
        /** 对白引号集（两两一组：开、闭）。 */
        val dialogueQuotes: String = NovelDialogue.DEFAULT_QUOTES,
    )

    /** 一条标注在正文里的绘制区间 `[start, end)` + 样式（[NovelAnnotations.STYLE_*]）。 */
    data class AnnotationMark(val start: Int, val end: Int, val style: Int)

    /** 段距：给段落末的换行符加底部间距（只影响该行高度，不改字符内容）。 */
    private class ParaGapSpan(private val extraPx: Int) : LineHeightSpan {
        override fun chooseHeight(
            text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int,
            fm: Paint.FontMetricsInt,
        ) {
            if (extraPx <= 0) return
            fm.descent += extraPx
            fm.bottom += extraPx
        }
    }

    /**
     * 隐藏空行（R55 / D-02）：挂在空行自己的换行符上，把该行行高压成 0。
     * 只挂 Span 不动字符，章节偏移 / 书签 / 进度口径完全不变。
     */
    private class BlankLineSpan : LineHeightSpan {
        override fun chooseHeight(
            text: CharSequence, start: Int, end: Int, spanstartv: Int, lineHeight: Int,
            fm: Paint.FontMetricsInt,
        ) {
            fm.top = 0
            fm.ascent = 0
            fm.descent = 0
            fm.bottom = 0
            fm.leading = 0
        }
    }

    /**
     * 对白段底色（R62 / D-06）：圆角矩形 + 内缩「内边距」，逐行绘制；
     * 只画背景不改字符，滚动与翻页的偏移口径都不变。
     */
    private class DialogueBgSpan(private val color: Int, private val insetPx: Int) : android.text.style.LineBackgroundSpan {
        override fun drawBackground(
            c: Canvas, p: Paint, left: Int, right: Int, top: Int, baseline: Int, bottom: Int,
            text: CharSequence, start: Int, end: Int, lnum: Int,
        ) {
            val old = p.color
            p.color = color
            val pad = insetPx.coerceAtLeast(0)
            val l = (left + pad).toFloat()
            val r = (right - pad).toFloat()
            val t = (top + pad / 3).toFloat()
            val b = (bottom - pad / 3).toFloat()
            if (r > l && b > t) {
                val rad = (insetPx * 1.6f).coerceAtLeast(4f)
                c.drawRoundRect(l, t, r, b, rad, rad, p)
            }
            p.color = old
        }
    }

    /**
     * 找出空行的换行符下标（空行 = 该换行符前一个字符也是换行，或位于文首）。
     * 纯函数便于单测；返回的是原文下标，可直接挂 [BlankLineSpan]。
     */
    fun blankLineBreaks(text: String): List<Int> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<Int>()
        for (i in text.indices) {
            if (text[i] == '\n' && (i == 0 || text[i - 1] == '\n')) out.add(i)
        }
        return out
    }

    private fun buildText(
        text: String,
        paraGapPx: Int,
        collapseBlank: Boolean = false,
        marks: List<AnnotationMark> = emptyList(),
        dialogue: Boolean = false,
        dialogueQuotes: String = NovelDialogue.DEFAULT_QUOTES,
        textColor: Int = 0xFF000000.toInt(),
    ): CharSequence {
        if (paraGapPx <= 0 && !collapseBlank && marks.isEmpty() && !dialogue) return text
        val paras = text.split('\n')
        val ssb = SpannableStringBuilder()
        val paraStarts = IntArray(paras.size)
        val paraEnds = IntArray(paras.size)
        for (i in paras.indices) {
            val p = paras[i]
            paraStarts[i] = ssb.length
            if (p.isNotEmpty()) ssb.append(p)
            paraEnds[i] = ssb.length
            if (i < paras.lastIndex) {
                // 空行不重复加段距，避免段间空白翻倍
                val prevNonEmpty = p.isNotEmpty()
                val nextNonEmpty = paras[i + 1].isNotEmpty()
                val pos = ssb.length
                ssb.append('\n')
                if (paraGapPx > 0 && prevNonEmpty && nextNonEmpty && pos < ssb.length) {
                    ssb.setSpan(ParaGapSpan(paraGapPx), pos, pos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        if (dialogue) {
            // R62 / D-06：对白段落底色 + 圆角；关开关时不加任何 Span，与旧版完全一致
            val flags = NovelDialogue.dialogueParas(paras, dialogueQuotes)
            val color = NovelDialogue.tint(textColor)
            for (i in paras.indices) {
                if (!flags[i]) continue
                val s = paraStarts[i]
                val e = paraEnds[i]
                if (e > s) ssb.setSpan(DialogueBgSpan(color, 14), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        if (collapseBlank) {
            for (i in blankLineBreaks(text)) {
                if (i < ssb.length) ssb.setSpan(BlankLineSpan(), i, i + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        // R57 / D-04：书内标注（只挂 Span 不改字符；越界区间夹回，空区间跳过）
        for (m in marks) {
            val s = m.start.coerceIn(0, ssb.length)
            val e = m.end.coerceIn(s, ssb.length)
            if (e <= s) continue
            when (m.style) {
                NovelAnnotations.STYLE_UNDERLINE ->
                    ssb.setSpan(UnderlineSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                NovelAnnotations.STYLE_SOFT -> {
                    ssb.setSpan(BackgroundColorSpan(NovelAnnotations.SOFT_COLOR), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    ssb.setSpan(UnderlineSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                else -> ssb.setSpan(BackgroundColorSpan(NovelAnnotations.HIGHLIGHT_COLOR), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return ssb
    }

    /** 滚动模式 TextView 也走同一套段落间距（把 [paraGapPx] 加到段末换行行高）。 */
    fun formatText(
        text: String,
        paraGapPx: Int,
        collapseBlank: Boolean = false,
        marks: List<AnnotationMark> = emptyList(),
        dialogue: Boolean = false,
        dialogueQuotes: String = NovelDialogue.DEFAULT_QUOTES,
        textColor: Int = 0xFF000000.toInt(),
    ): CharSequence = buildText(text, paraGapPx, collapseBlank, marks, dialogue, dialogueQuotes, textColor)

    /** 横向内边距：显式给了 [Config.paddingHPx] 就用它，否则沿用 [Config.paddingPx]。 */
    fun horizontalPadding(cfg: Config): Int = if (cfg.paddingHPx >= 0) cfg.paddingHPx else cfg.paddingPx

    /** 整块内容区宽度（扣除左右边距；双栏时含栏间距与两栏）。 */
    fun contentWidth(cfg: Config): Int =
        (cfg.widthPx - horizontalPadding(cfg) * 2).coerceAtLeast(1)

    /** 单栏宽度（双栏时两栏平分并扣栏间距）。 */
    fun columnWidth(cfg: Config): Int {
        val total = contentWidth(cfg)
        if (!cfg.twoColumn) return total
        return ((total - cfg.gutterPx.coerceAtLeast(0)) / 2).coerceAtLeast(1)
    }

    private fun paintOf(cfg: Config): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = cfg.textSizePx.coerceAtLeast(1f)
        color = cfg.textColor
        typeface = if (cfg.bold) Typeface.create(cfg.typeface, Typeface.BOLD) else cfg.typeface
    }

    /** 按配置构建整章 [StaticLayout]（分页与绘制共用，保证切页边界与渲染一致）。 */
    @SuppressLint("WrongConstant") // 值 1 与 LineBreaker.BREAK_STRATEGY_SIMPLE 相同；后者 API 29+ 不能直接引用
    fun buildLayout(text: String, cfg: Config): StaticLayout {
        val contentWidth = columnWidth(cfg)
        val cs = buildText(text, cfg.paraGapPx, cfg.collapseBlank, cfg.marks, cfg.dialogue, cfg.dialogueQuotes, cfg.textColor)
        return StaticLayout.Builder.obtain(cs, 0, cs.length, paintOf(cfg), contentWidth)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, cfg.lineSpacingMultiplier.coerceAtLeast(0.5f))
            .setIncludePad(false)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .build()
    }

    /**
     * 切页：返回每页起始字符偏移（首个恒为 0，严格递增）。
     * 空文本返回 `[0]`；单行高于整页时该行独占一页，不会死循环。
     * 双栏时按「一栏高度」切出栏起点，再两两合并为页（见 [spreadPages]）。
     */
    fun paginate(text: String, cfg: Config): List<Int> {
        if (text.isEmpty()) return listOf(0)
        val layout = buildLayout(text, cfg)
        val cols = paginateColumns(layout, cfg)
        return if (cfg.twoColumn) spreadPages(cols) else cols
    }

    /** 单栏视角的分页起点（双栏时每栏按内容区高度切，步进即「栏」）。 */
    fun paginateColumns(layout: StaticLayout, cfg: Config): List<Int> =
        paginateFromLayout(layout, cfg.heightPx, cfg.paddingPx)

    /** 把栏起点两两合并成页起点（第 0、2、4… 栏为每页起始，严格递增）。 */
    fun spreadPages(columnStarts: List<Int>): List<Int> {
        if (columnStarts.isEmpty()) return listOf(0)
        val out = ArrayList<Int>((columnStarts.size + 1) / 2)
        for (i in columnStarts.indices step 2) out.add(columnStarts[i])
        return out
    }

    /** 对已构建的整章 layout 切页（绘制侧复用同一 layout，避免重复排版）。 */
    fun paginateFromLayout(layout: StaticLayout, heightPx: Int, paddingPx: Int): List<Int> {
        val pageHeight = (heightPx - paddingPx * 2).coerceAtLeast(1)
        val starts = ArrayList<Int>()
        starts.add(0)
        var pageTop = 0
        for (l in 0 until layout.lineCount) {
            val top = layout.getLineTop(l)
            val bottom = layout.getLineBottom(l)
            if (bottom - pageTop > pageHeight && top > pageTop) {
                val start = layout.getLineStart(l)
                if (start > starts.last()) {
                    starts.add(start)
                    pageTop = top
                }
            }
        }
        return starts
    }

    /** 字符偏移落在第几页（二分；偏移越界夹到最后一页）。 */
    fun pageOfOffset(pages: List<Int>, offset: Int): Int {
        if (pages.isEmpty()) return 0
        var lo = 0
        var hi = pages.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (pages[mid] <= offset) {
                ans = mid
                lo = mid + 1
            } else hi = mid - 1
        }
        return ans
    }

    /** 第 [page] 页的字符区间 `[start, end)`（末页到文本末尾）。 */
    fun pageRange(text: String, pages: List<Int>, page: Int): Pair<Int, Int> {
        if (pages.isEmpty()) return 0 to text.length
        val p = page.coerceIn(0, pages.size - 1)
        val start = pages[p].coerceIn(0, text.length)
        val end = if (p + 1 < pages.size) pages[p + 1].coerceIn(start, text.length) else text.length
        return start to end
    }

    /**
     * 页码进度百分比（0..100）：按页位置估算章内进度，用于底部滑动条与「x/y 页」。
     */
    fun pagePercent(page: Int, totalPages: Int): Int {
        if (totalPages <= 0) return 0
        return ((page + 1) * 100 / totalPages).coerceIn(0, 100)
    }
}

/** 阅读配色：背景设置（0 跟随日夜 / 1 纸张 1 / 2 纸张 2 / 3 夜间 / 4 自定义）。 */
object NovelReaderStyle {
    /** 背景「自定义配色」档（R55 / D-02）：颜色来自 `novel_reader_theme_custom`。 */
    const val BG_CUSTOM = 4

    data class Colors(val bg: Int, val text: Int, val link: Int = text)

    /**
     * 自定义配色预设（R55 / D-02）：选一套即写入 `novel_reader_theme_custom`。
     * 顺序与 `R.array.novel_reader_custom_palette_names` 一一对应。
     */
    val CUSTOM_PALETTES: List<Colors> = listOf(
        Colors(0xFFF4ECD8.toInt(), 0xFF3B2F2F.toInt(), 0xFF8C5A2B.toInt()), // 羊皮纸
        Colors(0xFFCCE8CF.toInt(), 0xFF1E3A24.toInt(), 0xFF2E6B3E.toInt()), // 护眼绿
        Colors(0xFF1B1B1D.toInt(), 0xFFB9B4AE.toInt(), 0xFF7FB3D5.toInt()), // 墨夜
        Colors(0xFF10202E.toInt(), 0xFFCFE3F2.toInt(), 0xFF6FB6E8.toInt()), // 深海
        Colors(0xFFFFF3E0.toInt(), 0xFF4A3728.toInt(), 0xFFB35C00.toInt()), // 暖阳
        Colors(0xFFFDE8EE.toInt(), 0xFF4A2B35.toInt(), 0xFFB0466A.toInt()), // 樱粉
    )

    /**
     * [customTheme] 仅在 `bgMode == [BG_CUSTOM]` 时生效；解析失败回退「跟随日夜」，
     * 不让坏值把正文变成看不见的同色或透明。
     */
    fun colors(bgMode: Int, night: Boolean, customTheme: String? = null): Colors = when (bgMode) {
        1 -> Colors(0xFFF6F0E4.toInt(), 0xFF2A241E.toInt())
        2 -> Colors(0xFFE9F0E5.toInt(), 0xFF202B1E.toInt())
        3 -> Colors(0xFF0E0E0E.toInt(), 0xFFB8B1AA.toInt())
        BG_CUSTOM -> parseTheme(customTheme) ?: follow(night)
        else -> follow(night)
    }

    private fun follow(night: Boolean): Colors =
        if (night) Colors(0xFF121212.toInt(), 0xFFC9C2BC.toInt())
        else Colors(0xFFFAF7F3.toInt(), 0xFF2B2B2B.toInt())

    /**
     * 解析自定义配色串 `"bg,text[,link]"`（每段为 0..4294967295 的十进制或 `0x` 十六进制 ARGB）。
     * 段数不为 2..3 / 某段非法 / 背景与文字同色 → 返回 null。
     */
    fun parseTheme(raw: String?): Colors? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(',').map { it.trim() }
        if (parts.size !in 2..3) return null
        val nums = LongArray(parts.size)
        for (i in parts.indices) {
            val s = parts[i]
            val v = if (s.startsWith("0x", true)) s.substring(2).toLongOrNull(16)
            else s.toLongOrNull()
            if (v == null || v < 0 || v > 0xFFFFFFFFL) return null
            nums[i] = v
        }
        val bg = nums[0].toInt()
        val text = nums[1].toInt()
        val link = if (nums.size == 3) nums[2].toInt() else text
        if (bg == text) return null
        return Colors(bg, text, link)
    }

    /** 规范化自定义配色串：合法 → 统一三段十进制；非法 → 空串。 */
    fun normalizeTheme(raw: String?): String {
        val c = parseTheme(raw) ?: return ""
        return encodeTheme(c)
    }

    fun encodeTheme(c: Colors): String =
        "${c.bg.toLong() and 0xFFFFFFFFL},${c.text.toLong() and 0xFFFFFFFFL},${c.link.toLong() and 0xFFFFFFFFL}"

    /** 字体族：0 系统默认 / 1 衬线 / 2 无衬线（走系统 Typeface 体系，minSdk 24 无额外依赖）。 */
    fun typeface(family: Int, bold: Boolean): Typeface {
        val base = when (family) {
            1 -> Typeface.SERIF
            2 -> Typeface.SANS_SERIF
            else -> Typeface.DEFAULT
        }
        return if (bold) Typeface.create(base, Typeface.BOLD) else base
    }

    /**
     * 是否双栏（R55 / D-02）：仅左右翻页模式生效；自动档以可用宽度 ≥ 600dp 为界。
     * [columns]: 0 自动 / 1 单栏 / 2 双栏。
     */
    fun twoColumn(columns: Int, pageMode: Boolean, widthDp: Int): Boolean {
        if (!pageMode) return false
        return when (columns) {
            2 -> true
            0 -> widthDp >= 600
            else -> false
        }
    }
}
