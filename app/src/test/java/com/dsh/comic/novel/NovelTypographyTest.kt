package com.dsh.comic.novel

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.NovelPageView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 小说排版增强（R55 / D-02）：字体族 / 字重 / 内容宽度 / 隐藏空行 / 分栏 / 常亮 / 自定义配色。
 *
 * 需要真实文字测量（行高、栏宽、断行）→ `@GraphicsMode(NATIVE)`；
 * 非法值归一化、空行折叠只改行高不改字符下标、双栏页起点严格递增且覆盖全章。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelTypographyTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun cfg(
        w: Int = 400,
        h: Int = 300,
        pad: Int = 10,
        textSize: Float = 20f,
        lineMult: Float = 1.3f,
        paraGap: Int = 0,
        paddingH: Int = -1,
        typeface: Typeface = Typeface.SERIF,
        bold: Boolean = false,
        collapseBlank: Boolean = false,
        twoColumn: Boolean = false,
        gutterPx: Int = 0,
    ) = NovelPaging.Config(
        widthPx = w, heightPx = h, paddingPx = pad, textSizePx = textSize,
        lineSpacingMultiplier = lineMult, paraGapPx = paraGap,
        paddingHPx = paddingH, typeface = typeface, bold = bold, collapseBlank = collapseBlank,
        twoColumn = twoColumn, gutterPx = gutterPx,
    )

    // ---- 归一化纯函数 ----

    @Test
    fun normalizeFamilyWeightColumnsClamp() {
        assertEquals(0, NovelReaderPrefs.normalizeFamily(-3))
        assertEquals(2, NovelReaderPrefs.normalizeFamily(99))
        assertEquals(1, NovelReaderPrefs.normalizeFamily(1))
        assertEquals(0, NovelReaderPrefs.normalizeWeight(7))
        assertEquals(1, NovelReaderPrefs.normalizeWeight(1))
        assertEquals(0, NovelReaderPrefs.normalizeColumns(-1))
        assertEquals(2, NovelReaderPrefs.normalizeColumns(9))
        assertEquals(1, NovelReaderPrefs.normalizeColumns(1))
    }

    @Test
    fun normalizeWidthZeroOrNegativeMeansAutoOtherwiseClamped() {
        assertEquals(NovelReaderPrefs.WIDTH_AUTO, NovelReaderPrefs.normalizeWidth(0))
        assertEquals(NovelReaderPrefs.WIDTH_AUTO, NovelReaderPrefs.normalizeWidth(-50))
        assertEquals(280, NovelReaderPrefs.normalizeWidth(100))
        assertEquals(280, NovelReaderPrefs.normalizeWidth(280))
        assertEquals(480, NovelReaderPrefs.normalizeWidth(480))
        assertEquals(720, NovelReaderPrefs.normalizeWidth(9999))
    }

    // ---- 自定义配色 ----

    @Test
    fun parseThemeAcceptsDecimalAndHexAndDefaultsLinkToText() {
        val c = NovelReaderStyle.parseTheme("4294967295,4278190080")
        assertNotNull(c)
        assertEquals(-1, c!!.bg)
        assertEquals(0xFF000000.toInt(), c.text)
        assertEquals(c.text, c.link)
        val hex = NovelReaderStyle.parseTheme("0xFF102030, 0xFFE0D0C0 , 0xFF4080C0")
        assertNotNull(hex)
        assertEquals(0xFF102030.toInt(), hex!!.bg)
        assertEquals(0xFFE0D0C0.toInt(), hex.text)
        assertEquals(0xFF4080C0.toInt(), hex.link)
    }

    @Test
    fun parseThemeRejectsMalformedOrInvisibleTheme() {
        assertNull(NovelReaderStyle.parseTheme(null))
        assertNull(NovelReaderStyle.parseTheme(""))
        assertNull(NovelReaderStyle.parseTheme("123"))
        assertNull(NovelReaderStyle.parseTheme("1,2,3,4"))
        assertNull(NovelReaderStyle.parseTheme("abc,123"))
        assertNull(NovelReaderStyle.parseTheme("-1,123"))
        assertNull(NovelReaderStyle.parseTheme("4294967296,123"))
        // 背景 == 文字 → 不可读，拒绝
        assertNull(NovelReaderStyle.parseTheme("4294967295,4294967295"))
    }

    @Test
    fun encodeNormalizeRoundTripAndInvalidBecomesEmpty() {
        val p = NovelReaderStyle.CUSTOM_PALETTES[2]
        val enc = NovelReaderStyle.encodeTheme(p)
        assertEquals(p, NovelReaderStyle.parseTheme(enc))
        assertEquals(enc, NovelReaderStyle.normalizeTheme(" 0x${p.bg.toUInt().toString(16)},${p.text.toUInt()},${p.link.toUInt()} "))
        assertEquals("", NovelReaderStyle.normalizeTheme("garbage"))
        assertEquals("", NovelReaderStyle.normalizeTheme(null))
    }

    @Test
    fun colorsCustomThemeOnlyWhenCustomModeElseFallbackFollowDayNight() {
        val p = NovelReaderStyle.CUSTOM_PALETTES[0]
        val custom = NovelReaderStyle.colors(NovelReaderStyle.BG_CUSTOM, false, NovelReaderStyle.encodeTheme(p))
        assertEquals(p, custom)
        // 自定义档但配色串非法 → 回退跟随日夜（夜间）
        val fallback = NovelReaderStyle.colors(NovelReaderStyle.BG_CUSTOM, true, "bad")
        assertEquals(NovelReaderStyle.colors(NovelReaderPrefs.BG_FOLLOW, true).bg, fallback.bg)
        // 预设档不受自定义串影响
        val paper = NovelReaderStyle.colors(NovelReaderPrefs.BG_PAPER1, true, NovelReaderStyle.encodeTheme(p))
        assertEquals(NovelReaderStyle.colors(NovelReaderPrefs.BG_PAPER1, true), paper)
    }

    @Test
    fun prefsCustomThemeAndBgModeClampAndPersist() {
        NovelReaderPrefs.setBgMode(ctx, 99)
        assertEquals(NovelReaderPrefs.BG_CUSTOM, NovelReaderPrefs.bgMode(ctx))
        NovelReaderPrefs.setBgMode(ctx, -1)
        assertEquals(NovelReaderPrefs.BG_FOLLOW, NovelReaderPrefs.bgMode(ctx))

        NovelReaderPrefs.setThemeCustom(ctx, "garbage")
        assertEquals("", NovelReaderPrefs.themeCustom(ctx))
        val p = NovelReaderStyle.CUSTOM_PALETTES[3]
        NovelReaderPrefs.setThemeCustom(ctx, NovelReaderStyle.encodeTheme(p))
        assertEquals(p, NovelReaderStyle.parseTheme(NovelReaderPrefs.themeCustom(ctx)))

        NovelReaderPrefs.setContentWidthDp(ctx, 10)
        assertEquals(NovelReaderPrefs.WIDTH_MIN, NovelReaderPrefs.contentWidthDp(ctx))
        NovelReaderPrefs.setContentWidthDp(ctx, 5000)
        assertEquals(NovelReaderPrefs.WIDTH_MAX, NovelReaderPrefs.contentWidthDp(ctx))
        NovelReaderPrefs.setFontFamily(ctx, 9)
        assertEquals(NovelReaderPrefs.FAMILY_SANS, NovelReaderPrefs.fontFamily(ctx))
        NovelReaderPrefs.setFontWeight(ctx, 5)
        assertEquals(NovelReaderPrefs.WEIGHT_NORMAL, NovelReaderPrefs.fontWeight(ctx))
        NovelReaderPrefs.setColumns(ctx, 8)
        assertEquals(NovelReaderPrefs.COL_DOUBLE, NovelReaderPrefs.columns(ctx))
        NovelReaderPrefs.setHideBlank(ctx, true)
        assertTrue(NovelReaderPrefs.hideBlank(ctx))
        NovelReaderPrefs.setKeepScreenOn(ctx, true)
        assertTrue(NovelReaderPrefs.keepScreenOn(ctx))
    }

    // ---- 字体族 / 字重 ----

    @Test
    fun typefaceFamilyAndBoldStyles() {
        val serif = NovelReaderStyle.typeface(NovelReaderPrefs.FAMILY_SERIF, false)
        val sans = NovelReaderStyle.typeface(NovelReaderPrefs.FAMILY_SANS, false)
        val sys = NovelReaderStyle.typeface(NovelReaderPrefs.FAMILY_SYSTEM, false)
        assertNotNull(serif); assertNotNull(sans); assertNotNull(sys)
        val bold = NovelReaderStyle.typeface(NovelReaderPrefs.FAMILY_SERIF, true)
        assertTrue("加粗应带 BOLD 样式", bold.isBold)
        assertFalse(serif.isBold)
    }

    // ---- 内容宽度 / 栏宽 ----

    @Test
    fun contentWidthAndColumnWidthMath() {
        // 未设横向内边距 → 沿用 paddingPx
        val single = cfg(w = 400, pad = 10)
        assertEquals(10, NovelPaging.horizontalPadding(single))
        assertEquals(380, NovelPaging.contentWidth(single))
        assertEquals(380, NovelPaging.columnWidth(single))
        // 设了横向内边距（居中留白）
        val narrow = cfg(w = 400, pad = 10, paddingH = 60)
        assertEquals(60, NovelPaging.horizontalPadding(narrow))
        assertEquals(280, NovelPaging.contentWidth(narrow))
        // 双栏：两栏平分并扣栏间距
        val dual = cfg(w = 400, pad = 10, twoColumn = true, gutterPx = 20)
        assertEquals(380, NovelPaging.contentWidth(dual))
        assertEquals(180, NovelPaging.columnWidth(dual))
        // 栏间距大于总宽时不出现负宽
        val degenerate = cfg(w = 100, pad = 10, twoColumn = true, gutterPx = 500)
        assertEquals(1, NovelPaging.columnWidth(degenerate))
    }

    @Test
    fun twoColumnOnlyInPageModeAndAutoThreshold600dp() {
        assertFalse(NovelReaderStyle.twoColumn(NovelReaderPrefs.COL_DOUBLE, pageMode = false, widthDp = 800))
        assertTrue(NovelReaderStyle.twoColumn(NovelReaderPrefs.COL_DOUBLE, pageMode = true, widthDp = 360))
        assertFalse(NovelReaderStyle.twoColumn(NovelReaderPrefs.COL_SINGLE, pageMode = true, widthDp = 1200))
        assertFalse(NovelReaderStyle.twoColumn(NovelReaderPrefs.COL_AUTO, pageMode = true, widthDp = 599))
        assertTrue(NovelReaderStyle.twoColumn(NovelReaderPrefs.COL_AUTO, pageMode = true, widthDp = 600))
        assertFalse(NovelReaderStyle.twoColumn(NovelReaderPrefs.COL_AUTO, pageMode = false, widthDp = 800))
    }

    // ---- 隐藏空行 ----

    @Test
    fun blankLineBreaksFindsOnlyEmptyLineNewlines() {
        assertEquals(listOf(2, 5, 6), NovelPaging.blankLineBreaks("a\n\nb\n\n\nc"))
        assertEquals(emptyList<Int>(), NovelPaging.blankLineBreaks(""))
        assertEquals(emptyList<Int>(), NovelPaging.blankLineBreaks("abc"))
        assertEquals(listOf(0, 1), NovelPaging.blankLineBreaks("\n\n"))
        // "a\n\nb"：下标 0 a / 1 \n / 2 \n / 3 b → 空行的换行符在 2
        assertEquals(listOf(2), NovelPaging.blankLineBreaks("a\n\nb"))
        // 首行为空（文首换行）也算空行
        assertEquals(listOf(0), NovelPaging.blankLineBreaks("\nabc"))
    }

    @Test
    fun collapseBlankKeepsCharsAndOnlyZeroesBlankLineHeight() {
        val text = "第一段\n\n第二段\n\n\n第三段"
        val formatted = NovelPaging.formatText(text, 0, collapseBlank = true)
        assertEquals("折叠空行不能改字符数与下标", text.length, formatted.length)
        for (i in text.indices) assertEquals(text[i], formatted[i])
        val spans = (formatted as android.text.Spanned).getSpans(
            0, formatted.length, android.text.style.LineHeightSpan::class.java,
        )
        assertEquals(NovelPaging.blankLineBreaks(text).size, spans.size)
        val fm = Paint.FontMetricsInt().apply {
            top = -12; ascent = -12; descent = 12; bottom = 12; leading = 3
        }
        spans[0].chooseHeight(formatted, 0, 1, 0, 30, fm)
        assertEquals(0, fm.top); assertEquals(0, fm.ascent); assertEquals(0, fm.descent)
        assertEquals(0, fm.bottom); assertEquals(0, fm.leading)
        // 未开启时原样返回（无额外 span）
        val plain = NovelPaging.formatText(text, 0, collapseBlank = false)
        assertEquals(text, plain)
    }

    @Test
    fun layoutWithCollapsedBlankIsShorterButStillCoversSameText() {
        val text = (1..12).joinToString("\n\n") { "第${it}段正文内容，用于验证空行折叠后的排版高度变化。" }
        val withBlank = NovelPaging.buildLayout(text, cfg(h = 2000))
        val collapsed = NovelPaging.buildLayout(text, cfg(h = 2000, collapseBlank = true))
        assertTrue("折叠空行后整章高度应更矮", collapsed.height < withBlank.height)
        assertEquals(text.length, collapsed.text.length)
        // 末行末尾仍是原文最后一个字符
        assertEquals(text.last(), collapsed.text[text.length - 1])
    }

    // ---- 双栏分页 / 翻页视图 ----

    @Test
    fun spreadPagesTakesEveryOtherColumnStart() {
        assertEquals(listOf(0, 10, 20), NovelPaging.spreadPages(listOf(0, 5, 10, 15, 20)))
        assertEquals(listOf(0), NovelPaging.spreadPages(listOf(0)))
        assertEquals(listOf(0), NovelPaging.spreadPages(emptyList()))
    }

    @Test
    fun twoColumnPaginationPagesAreSpreadsOfColumnsAndCoverChapter() {
        val text = buildString {
            for (i in 1..60) append("第").append(i).append("段：夜色沉下来，城里的灯一盏一盏亮起，风从巷口吹过。\n")
        }
        val dual = cfg(h = 260, twoColumn = true, gutterPx = 16)
        val layout = NovelPaging.buildLayout(text, dual)
        val cols = NovelPaging.paginateColumns(layout, dual)
        val pages = NovelPaging.paginate(text, dual)
        assertEquals(NovelPaging.spreadPages(cols), pages)
        assertTrue("长文本双栏应至少翻两页", pages.size > 1)
        assertEquals(0, pages[0])
        for (i in 1 until pages.size) assertTrue("页起点严格递增", pages[i] > pages[i - 1])
        // 一页最多含两栏 → 页数约为栏数的一半
        assertEquals((cols.size + 1) / 2, pages.size)
        // 页区间首尾相接覆盖全章
        var covered = 0
        for (p in pages.indices) {
            val r = NovelPaging.pageRange(text, pages, p)
            assertEquals(covered, r.first)
            covered = r.second
        }
        assertEquals(text.length, covered)
        // 单栏同配置页数不少于双栏（每页只装一栏）
        val single = cfg(h = 260)
        val singlePages = NovelPaging.paginate(text, single)
        assertTrue(singlePages.size >= pages.size)
    }

    @Test
    fun pageViewTwoColumnLoadsAndTurnsPages() {
        val text = buildString {
            for (i in 1..80) append("第").append(i).append("段：长夜将尽，书页翻动的声音在屋里格外清晰。\n")
        }
        val view = NovelPageView(ctx)
        val w = View.MeasureSpec.makeMeasureSpec(420, View.MeasureSpec.EXACTLY)
        val h = View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
        view.measure(w, h)
        view.layout(0, 0, 420, 320)
        val c = cfg(w = 420, h = 320, paraGap = 2, twoColumn = true, gutterPx = 16, bold = true, collapseBlank = true)
        val colors = NovelReaderStyle.colors(NovelReaderPrefs.BG_FOLLOW, false)
        assertTrue(view.loadChapter(text, c, 0, colors))
        assertTrue("双栏应分多页", view.pageCount() > 1)
        assertEquals(0, view.currentOffset())
        assertEquals(0, view.currentPage())
        val first = view.currentPageRange()
        assertTrue(view.nextPage())
        assertEquals(1, view.currentPage())
        val second = view.currentPageRange()
        assertEquals("第二页起点应等于第一页区间终点", first.second, second.first)
        assertTrue(view.prevPage())
        assertEquals(0, view.currentPage())
        // 旋转 / 改设置后按字符偏移回位：seek 到中段偏移应落到同一页区间内
        val mid = text.length / 2
        view.seekToOffset(mid)
        val r = view.currentPageRange()
        assertTrue(r.first <= mid && mid <= r.second)
        // 换回单栏重新分页，偏移仍落在同一页区间内
        assertTrue(view.loadChapter(text, cfg(w = 420, h = 320, paraGap = 2), mid, colors))
        val r2 = view.currentPageRange()
        assertTrue(r2.first <= mid && mid <= r2.second)
    }
}
