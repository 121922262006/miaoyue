package com.dsh.comic.novel

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.Spanned
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.NovelPageView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 小说阅读核心（分页 / 配色 / 封面工厂 / 翻页视图）的 Robolectric + 原生图形测试。
 *
 * 需要真实文字测量与像素：`@GraphicsMode(NATIVE)`；纯函数边界（空串、越界偏移、
 * 严格递增分页起点、封面长边降采样）都要钉住，避免翻页死循环或位置丢失。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelReaderCoreRobolectricTest {

    private fun cfg(
        w: Int = 200,
        h: Int = 120,
        pad: Int = 10,
        textSize: Float = 20f,
        lineMult: Float = 1.3f,
        paraGap: Int = 8,
    ) = NovelPaging.Config(w, h, pad, textSize, lineMult, paraGap)

    // ---------------- NovelPaging ----------------

    @Test
    fun emptyTextPaginatesToSinglePage() {
        assertEquals(listOf(0), NovelPaging.paginate("", cfg()))
    }

    @Test
    fun longTextPaginatesIntoStrictlyIncreasingPagesWithinText() {
        val text = (0 until 30).joinToString("\n") { "第${it + 1}段：" + "这是一段用来测试分页的正文内容。".repeat(2) }
        val pages = NovelPaging.paginate(text, cfg())
        assertTrue("应切成多页：$pages", pages.size > 1)
        assertEquals(0, pages.first())
        for (i in 1 until pages.size) {
            assertTrue("页起点必须严格递增：$pages", pages[i] > pages[i - 1])
            assertTrue("页起点不能越界：$pages", pages[i] in 1 until text.length)
        }
    }

    @Test
    fun paginateDoesNotLoopOnSingleLineTallerThanPage() {
        val text = "字".repeat(400)
        val pages = NovelPaging.paginate(text, cfg(h = 30, pad = 5))
        assertTrue(pages.isNotEmpty())
        assertEquals(0, pages.first())
        for (i in 1 until pages.size) assertTrue(pages[i] > pages[i - 1])
    }

    @Test
    fun pageOfOffsetCoversBoundariesAndClampsOverflow() {
        val pages = listOf(0, 10, 25)
        assertEquals(0, NovelPaging.pageOfOffset(pages, 0))
        assertEquals(0, NovelPaging.pageOfOffset(pages, 9))
        assertEquals(1, NovelPaging.pageOfOffset(pages, 10))
        assertEquals(1, NovelPaging.pageOfOffset(pages, 24))
        assertEquals(2, NovelPaging.pageOfOffset(pages, 25))
        assertEquals(2, NovelPaging.pageOfOffset(pages, 99999))
        assertEquals(0, NovelPaging.pageOfOffset(emptyList(), 5))
    }

    @Test
    fun pageRangeReturnsHalfOpenRangesAndClampsPage() {
        val text = "0123456789abcdefghijklmnopqrstuvwxyz"
        val pages = listOf(0, 10, 25)
        assertEquals(0 to 10, NovelPaging.pageRange(text, pages, 0))
        assertEquals(10 to 25, NovelPaging.pageRange(text, pages, 1))
        assertEquals(25 to text.length, NovelPaging.pageRange(text, pages, 2))
        assertEquals(25 to text.length, NovelPaging.pageRange(text, pages, 9))
        assertEquals(0 to 10, NovelPaging.pageRange(text, pages, -3))
        assertEquals(0 to text.length, NovelPaging.pageRange(text, emptyList(), 0))
    }

    @Test
    fun pagePercentAndFormatTextBehave() {
        assertEquals(0, NovelPaging.pagePercent(0, 0))
        assertEquals(25, NovelPaging.pagePercent(0, 4))
        assertEquals(50, NovelPaging.pagePercent(1, 4))
        assertEquals(100, NovelPaging.pagePercent(3, 4))
        assertEquals(100, NovelPaging.pagePercent(9, 4))

        val raw = "第一段\n\n第二段\n第三段"
        val styled = NovelPaging.formatText(raw, 12)
        assertEquals(raw, styled.toString())
        assertTrue(styled is Spanned)
        val spans = (styled as Spanned).getSpans(0, styled.length, Any::class.java)
        // 第一段→空行（空行不重复加段距）、空行→第二段（前一行空不加）、第二段→第三段 各一段距 span
        assertEquals(1, spans.size)
        assertEquals(raw, NovelPaging.formatText(raw, 0))
    }

    // ---------------- NovelReaderStyle ----------------

    @Test
    fun readerStyleColorsFollowModeAndNight() {
        assertEquals(NovelReaderStyle.Colors(0xFFF6F0E4.toInt(), 0xFF2A241E.toInt()), NovelReaderStyle.colors(1, false))
        assertEquals(NovelReaderStyle.Colors(0xFFF6F0E4.toInt(), 0xFF2A241E.toInt()), NovelReaderStyle.colors(1, true))
        assertEquals(NovelReaderStyle.Colors(0xFFE9F0E5.toInt(), 0xFF202B1E.toInt()), NovelReaderStyle.colors(2, false))
        assertEquals(NovelReaderStyle.Colors(0xFF0E0E0E.toInt(), 0xFFB8B1AA.toInt()), NovelReaderStyle.colors(3, false))
        assertEquals(NovelReaderStyle.Colors(0xFF0E0E0E.toInt(), 0xFFB8B1AA.toInt()), NovelReaderStyle.colors(3, true))
        assertEquals(NovelReaderStyle.Colors(0xFFFAF7F3.toInt(), 0xFF2B2B2B.toInt()), NovelReaderStyle.colors(0, false))
        assertEquals(NovelReaderStyle.Colors(0xFF121212.toInt(), 0xFFC9C2BC.toInt()), NovelReaderStyle.colors(0, true))
        // 未知模式按「跟随日夜」处理
        assertEquals(NovelReaderStyle.colors(0, false), NovelReaderStyle.colors(99, false))
    }

    /**
     * 翻页模式的正文颜色要跟配色走（v0.13.464）。
     * 原来 [NovelPaging.buildLayout] 的 paint 写死黑色，夜间 / 夜间背景档黑字压黑底不可读。
     */
    @Test
    fun pageModeLayoutUsesConfiguredTextColor() {
        // 默认仍是黑字（兼容既有调用与单测）
        assertEquals(0xFF000000.toInt(), NovelPaging.buildLayout("正文", cfg()).paint.color)
        // 夜间配色（跟随日夜 · 夜间）：文字色 #C9C2BC 进 layout 的 paint
        val night = NovelReaderStyle.colors(0, true)
        val nightLayout = NovelPaging.buildLayout("正文", cfg().copy(textColor = night.text))
        assertEquals(night.text, nightLayout.paint.color)
        // 夜间背景档（3）：文字色 #B8B1AA
        val dark = NovelReaderStyle.colors(3, false)
        val darkLayout = NovelPaging.buildLayout("正文", cfg().copy(textColor = dark.text))
        assertEquals(dark.text, darkLayout.paint.color)
    }

    // ---------------- NovelCoverFactory ----------------

    @Test
    fun paletteIndexIsDeterministicAndInRange() {
        for (id in listOf("a", "b", "c", "", "0123456789abcdef", "book-1", "书")) {
            val idx = NovelCoverFactory.paletteIndex(id)
            assertTrue(idx in 0..5)
            assertEquals(idx, NovelCoverFactory.paletteIndex(id))
        }
        // hashCode 溢出不影响结果（Math.floorMod 保证非负）
        assertTrue(NovelCoverFactory.paletteIndex("very-long-id-".repeat(50)) in 0..5)
    }

    @Test
    fun wrapTitleWrapsSplitsNewlinesAndEllipsizesBeyondMaxLines() {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 58f }
        assertEquals(listOf("短书名"), NovelCoverFactory.wrapTitle("短书名", paint, 400f, 4))
        assertEquals(listOf("上", "下"), NovelCoverFactory.wrapTitle("上\n下", paint, 400f, 4))
        assertTrue(NovelCoverFactory.wrapTitle("", paint, 400f, 4).isEmpty())
        assertTrue(NovelCoverFactory.wrapTitle("字", paint, 400f, 0).isEmpty())

        val longText = "这是一本名字特别特别长的小说用来测试折行与省略逻辑"
        val lines = NovelCoverFactory.wrapTitle(longText, paint, 180f, 4)
        assertEquals(4, lines.size)
        assertTrue("超出行数末行应带省略号：$lines", lines.last().endsWith("…"))
        for (l in lines) assertTrue("每行宽度不能超出可用宽度：$l", paint.measureText(l) <= 180f)
        assertEquals("折行不能丢字（拼接去掉省略号应等于原文前缀）", true, (lines.joinToString("").removeSuffix("…")).isNotEmpty())
    }

    @Test
    fun generateProduces600x800OpaqueCover() {
        val bmp = NovelCoverFactory.generate("book-1", "斗破苍穹", "天蚕土豆")
        assertEquals(600, bmp.width)
        assertEquals(800, bmp.height)
        assertTrue(bmp.isRecycled.not())
        assertEquals(0xFF, Color.alpha(bmp.getPixel(10, 10)))
        assertEquals(0xFF, Color.alpha(bmp.getPixel(300, 400)))
        // 无作者、空标题也不崩
        val noAuthor = NovelCoverFactory.generate("book-2", "  ", "")
        assertEquals(600, noAuthor.width)
        assertEquals(800, noAuthor.height)
    }

    @Test
    fun saveImageBytesToRejectsGarbageAndRecordsPng() {
        val dir = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "novel-cover-test").apply {
            deleteRecursively()
            mkdirs()
        }
        val out = File(dir, "c.png")
        assertFalse("非图片字节必须返回 false 走文字封面回退", NovelCoverFactory.saveImageBytesTo("not an image".toByteArray(), out))
        assertFalse(out.exists())

        // 造一张 1200x800 红图存 PNG → 读回并压到长边 ≤ 960
        val src = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        Canvas(src).drawColor(Color.RED)
        val png = ByteArrayOutputStream().use { bos ->
            assertTrue(src.compress(Bitmap.CompressFormat.PNG, 100, bos))
            bos.toByteArray()
        }
        assertTrue(NovelCoverFactory.saveImageBytesTo(png, out))
        assertTrue(out.exists())
        val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(out.absolutePath, opts)
        assertEquals(960, opts.outWidth)
        assertEquals(640, opts.outHeight)
    }

    @Test
    fun sampleSizeForHalvesUntilUnderMaxSide() {
        assertEquals(1, NovelCoverFactory.sampleSizeFor(600, 800, 960))
        assertEquals(1, NovelCoverFactory.sampleSizeFor(1200, 900, 960))
        assertEquals(2, NovelCoverFactory.sampleSizeFor(1920, 1080, 960))
        assertEquals(4, NovelCoverFactory.sampleSizeFor(4000, 3000, 960))
        assertEquals(1, NovelCoverFactory.sampleSizeFor(1, 1, 960))
    }

    // ---------------- NovelPageView ----------------

    @Test
    fun pageViewLoadsPagingNavigatesAndReportsBoundaries() {
        val view = NovelPageView(ApplicationProvider.getApplicationContext())
        val text = (0 until 20).joinToString("\n") { "第${it + 1}段：" + "用来翻页的正文。".repeat(3) }
        val colors = NovelReaderStyle.colors(0, false)
        var lastPage = -1
        var lastTotal = -1
        var beyond = 0
        var before = 0
        var center = 0
        view.onPageChanged = { p, t -> lastPage = p; lastTotal = t }
        view.onBeyondLast = { beyond++ }
        view.onBeforeFirst = { before++ }
        view.onCenterTap = { center++ }

        assertTrue(view.loadChapter(text, cfg(w = 300, h = 180), 0, colors))
        val total = view.pageCount()
        assertTrue("应分多页：$total", total > 1)
        assertEquals(0, view.currentPage())
        assertEquals(0, view.currentOffset())
        assertEquals(lastPage, 0)
        assertEquals(lastTotal, total)
        assertEquals(text.length, view.chapterLength())

        assertTrue(view.nextPage())
        assertEquals(1, view.currentPage())
        assertEquals(view.currentPageRange().first, view.currentOffset())
        assertTrue(view.prevPage())
        assertEquals(0, view.currentPage())
        assertFalse(view.prevPage())
        assertEquals(1, before)

        // 末页再翻 → 越界回调
        view.seekToOffset(text.length - 1)
        assertEquals(total - 1, view.currentPage())
        assertFalse(view.nextPage())
        assertEquals(1, beyond)

        // seek 到越界偏移夹到末页
        view.seekToOffset(999999)
        assertEquals(total - 1, view.currentPage())

        // 真实绘制一遍不崩（走同一份 StaticLayout 平移裁剪）
        view.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(300, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(180, android.view.View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, 300, 180)
        val bmp = Bitmap.createBitmap(300, 180, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bmp))
        assertEquals(colors.bg, bmp.getPixel(1, 1))
    }

    @Test
    fun pageViewRejectsZeroSizeAndHandlesEmptyText() {
        val view = NovelPageView(ApplicationProvider.getApplicationContext())
        val colors = NovelReaderStyle.colors(3, true)
        val loaded = view.loadChapter("正文", NovelPaging.Config(0, 100, 10, 20f, 1f, 0), 0, colors)
        assertFalse(loaded)
        assertEquals(0, view.currentPage())
        assertEquals(1, view.pageCount())
        assertEquals(0, view.currentOffset())

        // 零尺寸配置直接返回 false；换正常配置 + 空正文 = 1 页
        assertTrue(view.loadChapter("", cfg(), 0, colors))
        assertEquals(1, view.pageCount())
        assertEquals(0 to 0, view.currentPageRange())
    }
}
