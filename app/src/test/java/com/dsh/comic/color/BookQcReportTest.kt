package com.dsh.comic.color

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.OfflineEnhanceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 上色自检落盘（[BookQcReport]）的判据测试。
 *
 * 重点钉两件**纯看代码看不出来、但会静默丢证据**的事：
 * 1. 报告放在书目录内，`OfflineEnhanceStore.clearFor` 能顺手清掉它（放 `offline/qc/` 就残留）；
 * 2. worker 分多个充电窗口跑一本书，报告必须**跨轮累计**、同页号去重——每轮 clear 的话
 *    用户永远只看得到最后一轮那 20 页。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BookQcReportTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val KEY = "comic:///book/一"
    private val BACKEND = "color"

    private fun entry(index: Int, paper: Float? = 1f, rejected: Boolean = false) =
        BookQcReport.Entry(index, paper, null, null, null, rejected)

    // ---------- entryOf：NaN → null ----------

    @Test
    fun entryOf_nanBecomesNull() {
        val q = BookQc.PageQc(Float.NaN, 3f, 4f, Float.NaN)
        val e = BookQcReport.entryOf(7, q, rejected = true)
        assertEquals(7, e.index)
        assertNull(e.paper)
        assertEquals(3f, e.dark!!, 0f)
        assertEquals(4f, e.darkWarm!!, 0f)
        assertNull(e.edge)
        assertTrue(e.rejected)
    }

    // ---------- violated()：与 BookQc.PageQc.violations() 同口径 ----------

    @Test
    fun violated_eachThresholdIsStrictlyGreater() {
        // 等于阈值不算超（与 BookQc 的 `> TH` 一致）
        assertFalse(entry(0, paper = BookQc.PAPER_TH).violated())
        assertTrue(entry(0, paper = BookQc.PAPER_TH + 0.1f).violated())
        assertFalse(entry(0, paper = BookQc.PAPER_TH).let {
            it.copy(paper = null, dark = BookQc.DARK_TH)
        }.violated())
        assertTrue(entry(0).copy(dark = BookQc.DARK_TH + 0.1f).violated())
        assertTrue(entry(0).copy(darkWarm = BookQc.DARK_WARM_TH + 0.1f).violated())
        assertTrue(entry(0).copy(edge = BookQc.EDGE_TH + 0.1f).violated())
    }

    @Test
    fun violated_nullMaskIsSkipped() {
        // 样本不足的页四项全 null：不能凭空判超标
        val e = BookQcReport.Entry(0, null, null, null, null, rejected = false)
        assertFalse(e.violated())
    }

    @Test
    fun violated_isIndependentOfRejected() {
        // 两个字段故意分开：violated = 按当前阈值重算，rejected = 门禁当时真的拦了没拦
        assertTrue(entry(0, paper = 99f, rejected = false).violated())
        assertFalse(entry(1, paper = 1f, rejected = true).violated())
    }

    // ---------- 编解码 ----------

    @Test
    fun encodeDecode_roundTrip() {
        val src = BookQcReport.Entry(12, 8.3f, null, 2.1f, 5f, true)
        assertEquals(src, BookQcReport.decode(BookQcReport.encode(src)))
    }

    @Test
    fun encodeDecode_allNullMetrics() {
        val src = BookQcReport.Entry(3, null, null, null, null, false)
        assertEquals(src, BookQcReport.decode(BookQcReport.encode(src)))
    }

    @Test
    fun decode_rejectsGarbageAndNegativeIndex() {
        assertNull(BookQcReport.decode(""))
        assertNull(BookQcReport.decode("not json"))
        assertNull(BookQcReport.decode("""{"i":-1,"paper":1}"""))
        assertNull(BookQcReport.decode("""{"i":0,"rejected":true}extra"""))
    }

    // ---------- 摘要口径 ----------

    @Test
    fun summary_empty() {
        assertEquals("还没有自检记录", BookQcReport.summary(emptyList()))
    }

    @Test
    fun summary_countsActualRejectionNotCurrentThreshold() {
        // 阈值以后调过的话 violated() 和 rejected 会不一致；摘要必须说"当时真被挡了几页"
        val entries = listOf(
            entry(0, paper = 99f, rejected = false), // 现在超标，当时没拦
            entry(1, paper = 1f, rejected = true),   // 现在不超，当时拦了
        )
        assertEquals("2 页中 1 页被挡（已退回原图，不影响阅读）", BookQcReport.summary(entries))
    }

    @Test
    fun summary_allPass() {
        assertEquals("2 页中 0 页被挡（三项全过）", BookQcReport.summary(listOf(entry(0), entry(1))))
    }

    // ---------- 路径：跟着书目录走 ----------

    @Test
    fun fileFor_livesInsideBookDir() {
        val f = BookQcReport.fileFor(ctx, KEY, 2, BACKEND)
        assertEquals(
            "报告必须在书目录内，否则 clearFor 清不掉",
            OfflineEnhanceStore.dirFor(ctx, KEY, 2, BACKEND).parentFile,
            f.parentFile,
        )
        assertNotNull(f.parentFile)
        assertFalse("不能落到 offline/qc/ 平级目录", f.parentFile?.name == "qc")
        assertTrue(f.name.startsWith("qc_"))
        assertTrue(f.name.endsWith("_L2.jsonl"))
    }

    @Test
    fun fileFor_backendAndLevelAreIsolated() {
        val a = BookQcReport.fileFor(ctx, KEY, 2, "color")
        val b = BookQcReport.fileFor(ctx, KEY, 2, "superres")
        val c = BookQcReport.fileFor(ctx, KEY, 3, "color")
        assertFalse(a.path == b.path)
        assertFalse(a.path == c.path)
    }

    @Test
    fun clearFor_alsoRemovesQcReport() {
        BookQcReport.clear(ctx, KEY, 2, BACKEND)
        BookQcReport.append(ctx, KEY, 2, BACKEND, entry(0, rejected = true))
        assertTrue(BookQcReport.fileFor(ctx, KEY, 2, BACKEND).isFile)

        OfflineEnhanceStore.clearFor(ctx, KEY)

        assertFalse("清预增强必须连自检报告一起清掉", BookQcReport.fileFor(ctx, KEY, 2, BACKEND).isFile)
    }

    // ---------- append/read：跨轮累计、去重、坏行容错 ----------

    @Test
    fun append_accumulatesAcrossRoundsAndDeduplicatesByPage() {
        BookQcReport.clear(ctx, KEY, 2, BACKEND)
        BookQcReport.append(ctx, KEY, 2, BACKEND, entry(0, paper = 1f))
        BookQcReport.append(ctx, KEY, 2, BACKEND, entry(1, paper = 2f))
        assertEquals(2, BookQcReport.read(ctx, KEY, 2, BACKEND).size)

        // 下一轮重测第 1 页（上一轮 save 失败就会这样）：覆盖旧值，页数不涨
        BookQcReport.append(ctx, KEY, 2, BACKEND, entry(1, paper = 9f, rejected = true))
        val got = BookQcReport.read(ctx, KEY, 2, BACKEND)
        assertEquals(2, got.size)
        assertEquals(9f, got.first { it.index == 1 }.paper!!, 0f)
        assertTrue(got.first { it.index == 1 }.rejected)
    }

    @Test
    fun read_skipsBadLines() {
        BookQcReport.clear(ctx, KEY, 2, BACKEND)
        val f = BookQcReport.fileFor(ctx, KEY, 2, BACKEND)
        f.parentFile?.mkdirs()
        f.appendText("坏行不是 JSON\n")
        f.appendText(BookQcReport.encode(entry(4, paper = 5f)) + "\n")
        f.appendText("\n")
        val got = BookQcReport.read(ctx, KEY, 2, BACKEND)
        assertEquals(1, got.size)
        assertEquals(4, got[0].index)
    }

    @Test
    fun clear_removesOnlyThisBackendAndLevel() {
        BookQcReport.clear(ctx, KEY, 2, BACKEND)
        BookQcReport.append(ctx, KEY, 2, BACKEND, entry(0))
        BookQcReport.append(ctx, KEY, 3, BACKEND, entry(0))

        assertTrue(BookQcReport.clear(ctx, KEY, 2, BACKEND))
        assertTrue(BookQcReport.read(ctx, KEY, 2, BACKEND).isEmpty())
        assertEquals(1, BookQcReport.read(ctx, KEY, 3, BACKEND).size)
    }
}
