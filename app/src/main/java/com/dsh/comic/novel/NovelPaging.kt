package com.dsh.comic.novel

import android.annotation.SuppressLint
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LineHeightSpan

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
    )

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

    private fun buildText(text: String, paraGapPx: Int): CharSequence {
        if (paraGapPx <= 0) return text
        val paras = text.split('\n')
        val ssb = SpannableStringBuilder()
        for (i in paras.indices) {
            val p = paras[i]
            if (p.isNotEmpty()) ssb.append(p)
            if (i < paras.lastIndex) {
                // 空行不重复加段距，避免段间空白翻倍
                val prevNonEmpty = p.isNotEmpty()
                val nextNonEmpty = paras[i + 1].isNotEmpty()
                val pos = ssb.length
                ssb.append('\n')
                if (prevNonEmpty && nextNonEmpty && pos < ssb.length) {
                    ssb.setSpan(ParaGapSpan(paraGapPx), pos, pos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        return ssb
    }

    /** 滚动模式 TextView 也走同一套段落间距（把 [paraGapPx] 加到段末换行行高）。 */
    fun formatText(text: String, paraGapPx: Int): CharSequence = buildText(text, paraGapPx)

    private fun paintOf(cfg: Config): TextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = cfg.textSizePx.coerceAtLeast(1f)
        color = cfg.textColor
        typeface = Typeface.SERIF
    }

    /** 按配置构建整章 [StaticLayout]（分页与绘制共用，保证切页边界与渲染一致）。 */
    @SuppressLint("WrongConstant") // 值 1 与 LineBreaker.BREAK_STRATEGY_SIMPLE 相同；后者 API 29+ 不能直接引用
    fun buildLayout(text: String, cfg: Config): StaticLayout {
        val contentWidth = (cfg.widthPx - cfg.paddingPx * 2).coerceAtLeast(1)
        val cs = buildText(text, cfg.paraGapPx)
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
     */
    fun paginate(text: String, cfg: Config): List<Int> {
        if (text.isEmpty()) return listOf(0)
        val layout = buildLayout(text, cfg)
        return paginateFromLayout(layout, cfg.heightPx, cfg.paddingPx)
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

/** 阅读配色：背景设置（0 跟随日夜 / 1 纸张 1 / 2 纸张 2 / 3 夜间）。 */
object NovelReaderStyle {
    data class Colors(val bg: Int, val text: Int)

    fun colors(bgMode: Int, night: Boolean): Colors = when (bgMode) {
        1 -> Colors(0xFFF6F0E4.toInt(), 0xFF2A241E.toInt())
        2 -> Colors(0xFFE9F0E5.toInt(), 0xFF202B1E.toInt())
        3 -> Colors(0xFF0E0E0E.toInt(), 0xFFB8B1AA.toInt())
        else -> if (night) Colors(0xFF121212.toInt(), 0xFFC9C2BC.toInt())
        else Colors(0xFFFAF7F3.toInt(), 0xFF2B2B2B.toInt())
    }
}
