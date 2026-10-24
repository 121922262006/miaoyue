package com.dsh.comic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * 页尺寸缓存「预热 / 登记」的会话级测试（Robolectric + 真实文件夹会话）。
 *
 * 背景（黑幕修复 2026-10-24）：连续滚动的 item 占位高度全靠 [ComicSession.pageSizeCached]，
 * 而它原来只在开书时预热「前 5 页 + 续读页±2」——窗口外的页尺寸永远是"未知"，
 * item 退回整屏黑底，图片解码后又没人重算高度，页间就是大段黑幕。
 * 修复后有两路补尺寸：全章 [ComicSession.warmSizes]（返回新学到几张，宿主据此刷新）
 * 与解码时 [ComicSession.noteSize]。这里把两条路的语义钉住：
 *
 * - warmSizes 只数「这次真学到的」：读不出的页不算（宿主不为零收获白刷一遍）；
 * - 已缓存页不重复学习（幂等，第二次预热返回 0）；
 * - noteSize 直接喂占位高度计算，坏参数（越界/非正数）必须被拒收；
 * - 读不出尺寸的页缓存"空记录"，避免反复重读同一个坏文件头。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ComicSessionSizeWarmTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** 手工 PNG 头（8 字节签名 + IHDR，宽高大端）：ImageSize.png 只读前 24 字节，无需真编码器 */
    private fun pngBytes(w: Int, h: Int): ByteArray {
        val b = ByteArray(33)
        b[0] = 0x89.toByte(); b[1] = 0x50; b[2] = 0x4E; b[3] = 0x47
        b[4] = 0x0D; b[5] = 0x0A; b[6] = 0x1A; b[7] = 0x0A
        b[8] = 0; b[9] = 0; b[10] = 0; b[11] = 13          // IHDR 数据长
        b[12] = 0x49; b[13] = 0x48; b[14] = 0x44; b[15] = 0x52
        fun put32(off: Int, v: Int) { for (i in 0..3) b[off + i] = (v ushr ((3 - i) * 8)).toByte() }
        put32(16, w); put32(20, h)
        b[24] = 8   // 位深
        b[25] = 2   // RGB
        return b
    }

    /** 开一本 FOLDER 会话：[readablePages] 页是合法 PNG，其余页是垃圾字节 */
    private fun openComic(totalPages: Int, readablePages: Int = totalPages): ComicSession {
        val dir = tmp.newFolder("book")
        for (i in 1..totalPages) {
            val f = File(dir, String.format("%03d.png", i))
            if (i <= readablePages) f.writeBytes(pngBytes(800 + i, 1200 + i)) else f.writeText("x")
        }
        val comic = Comic(
            uri = Uri.fromFile(dir),
            title = "尺寸预热测试",
            kind = Comic.Kind.FOLDER,
            pageCount = totalPages,
            sizeBytes = 0L,
        )
        return ComicSession.open(ApplicationProvider.getApplicationContext<Context>(), comic)
    }

    @Test
    fun warmSizesCountsOnlyNewlyLearnedPages() {
        openComic(3).use { s ->
            assertEquals(3, s.warmSizes(0 until 3))
            // 已缓存 → 幂等：第二次预热一张都没学到（宿主不用刷新）
            assertEquals(0, s.warmSizes(0 until 3))
            // 越界下标安全忽略
            assertEquals(0, s.warmSizes(listOf(-1, 3, 99)))
        }
    }

    @Test
    fun unreadablePagesAreNotCountedButRemembered() {
        // 第 3 页是垃圾字节：学不到尺寸，但"查过但没有"要记住（不反复重读坏文件）
        openComic(3, readablePages = 2).use { s ->
            assertEquals(2, s.warmSizes(0 until 3))
            assertNull(s.pageSizeCached(2))
            assertEquals(0, s.warmSizes(listOf(2)))   // 空记录已存在，不再算"学到"
        }
    }

    @Test
    fun noteSizeFeedsPlaceholderHeight() {
        openComic(2).use { s ->
            assertNull(s.pageSizeCached(0))
            s.noteSize(0, 800, 2000)
            val size = s.pageSizeCached(0)
            assertNotNull(size)
            assertEquals(800, size!!.width)
            assertEquals(2000, size.height)
            // 占位高度（连续 + 适宽 + 页间贴合）：1080 × 2.5 = 2700 ——
            // noteSize 的值直接决定 item 高度，错了就是黑幕/拉伸
            assertEquals(2700, PageSizing.itemHeight(size, 1080, true, true, seamlessAll = true))
        }
    }

    @Test
    fun noteSizeRejectsInvalidInput() {
        openComic(2).use { s ->
            s.noteSize(-1, 800, 2000)      // 越界页号
            s.noteSize(2, 800, 2000)       // == pageCount
            s.noteSize(0, 0, 2000)         // 非正宽
            s.noteSize(0, 800, -1)         // 非正高
            assertNull(s.pageSizeCached(0))
            assertNull(s.pageSizeCached(-1))
            assertNull(s.pageSizeCached(2))
        }
    }
}
