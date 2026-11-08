package com.dsh.comic.color

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 出书自检（[BookQc]）三项物理指标的判据测试。
 *
 * 测试色块都手算了 YCbCr（ITU-R 601-2，与实现同口径）：
 * - 暖脏底 `DCEBA0`：cm≈35（纸白超标）、非肤色区（Cr 126.6 <130）
 * - 褐暗部 `3C2820`：cm≈13（不超暗部阈值）、Cr−128≈+10.7（暖偏超标）
 * - 蓝页边 `C8D8F0`：Y≈214（>200 进环带）、偏色≈17.8（超标）
 * - 肤色 `E8B98C`：Cr 155 / Cb 97.5，落在豁免区间内
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BookQcTest {

    private val warmBg = 0xFFDCEBA0.toInt()   // 模型把纸刷成脏黄绿
    private val brownDark = 0xFF3C2820.toInt() // 模型把黑刷成红褐
    private val blueRing = 0xFFC8D8F0.toInt()  // 页边蒙了层蓝
    private val skinTone = 0xFFE8B98C.toInt()

    private fun bitmap(w: Int, h: Int, base: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(base)
        return b
    }

    private fun rect(bmp: Bitmap, l: Int, t: Int, r: Int, b2: Int, color: Int) {
        val c = Canvas(bmp)
        c.drawRect(l.toFloat(), t.toFloat(), r.toFloat(), b2.toFloat(), Paint().apply { this.color = color })
    }

    /** 干净页：白纸 + 一块黑。三项必须全过。 */
    @Test
    fun cleanPagePassesAllThree() {
        val src = bitmap(200, 300, 0xFFFFFFFF.toInt())
        rect(src, 80, 130, 120, 170, 0xFF000000.toInt())
        val out = bitmap(200, 300, 0xFFFFFFFF.toInt())
        rect(out, 80, 130, 120, 170, 0xFF000000.toInt())

        val q = BookQc.measure(out, src)
        assertTrue("纸白必须≈0（实际 ${q.paper}）", q.paper < 1f)
        assertTrue("暗部必须≈0（实际 ${q.dark}）", q.dark < 1f)
        assertTrue("暖偏必须≈0（实际 ${q.darkWarm}）", q.darkWarm < 1f)
        assertTrue("页边必须≈0（实际 ${q.edge}）", q.edge < 1f)
        assertTrue("干净页不能有点名（实际 ${q.violations()}）", q.violations().isEmpty())
    }

    /** 脏色页：纸底刷黄 + 暗部刷褐。纸白/暖偏/页边点名，暗部色度本身不超（13<14）。 */
    @Test
    fun dirtyPageFlagsPaperWarmAndEdgeButNotDarkChroma() {
        val src = bitmap(200, 300, 0xFFFFFFFF.toInt())
        rect(src, 80, 130, 120, 170, 0xFF000000.toInt())
        val out = bitmap(200, 300, warmBg)
        rect(out, 80, 130, 120, 170, brownDark)

        val q = BookQc.measure(out, src)
        val v = q.violations()
        assertTrue("纸白必须点名（实际 ${q.paper}）", v.any { it.startsWith("纸白") })
        assertTrue("暖偏必须点名（实际 ${q.darkWarm}）", v.any { it.startsWith("暗部偏红褐") })
        assertTrue(
            "暗部色度 13<14 不能点'暗部发色'——暖偏是独立指标（实际 $v）",
            v.none { it.startsWith("暗部发色") }
        )
        assertTrue("脏底也会带偏页边（实际 ${q.edge}）", v.any { it.startsWith("页边") })
    }

    /** 只有页边蒙色：环带点名，纸白/暗部都不沾。 */
    @Test
    fun tintedRingFlagsOnlyEdge() {
        val src = bitmap(200, 300, 0xFFFFFFFF.toInt())
        rect(src, 80, 130, 120, 170, 0xFF000000.toInt())
        val out = bitmap(200, 300, blueRing)
        // 中间挖回白纸（环带宽约 17px@200×300，25px 的白芯保证环带全是蓝）
        rect(out, 25, 25, 175, 275, 0xFFFFFFFF.toInt())
        rect(out, 80, 130, 120, 170, 0xFF000000.toInt())

        val q = BookQc.measure(out, src)
        val v = q.violations()
        assertTrue("页边必须点名（实际 ${q.edge}）", v.any { it.startsWith("页边") })
        assertEquals("只有页边这一条（实际 $v）", 1, v.size)
    }

    /** 纯灰页：三个掩膜全都样本不足 → 指标 NaN，判项必须跳过而不是误报。 */
    @Test
    fun insufficientMaskYieldsNaNAndNoViolation() {
        val src = bitmap(200, 300, 0xFF808080.toInt())
        val out = bitmap(200, 300, 0xFF808080.toInt())

        val q = BookQc.measure(out, src)
        assertTrue("没有纸白像素 → NaN", q.paper.isNaN())
        assertTrue("没有暗部像素 → NaN", q.dark.isNaN())
        assertTrue("环带 Y=128 不进样本 → NaN", q.edge.isNaN())
        assertTrue("NaN 项不能误报（实际 ${q.violations()}）", q.violations().isEmpty())
    }

    /**
     * 肤色豁免：纸白区大部分被皮肤盖住时，纸白中位必须仍取自**剩下的白**，
     * 不能被肤色拉爆（PC paper_wash 同一条豁免，这里钉的是 QC 口径一致）。
     */
    @Test
    fun skinPatchIsExcludedFromPaperMetric() {
        val src = bitmap(200, 300, 0xFFFFFFFF.toInt())
        val out = bitmap(200, 300, 0xFFFFFFFF.toInt())
        // 皮肤盖住大部分"纸面"（src 里这些像素 g=255，仍进纸白掩膜候选）
        rect(out, 20, 40, 180, 260, skinTone)

        val q = BookQc.measure(out, src)
        assertTrue(
            "肤色必须被豁免，纸白只算剩下的白（实际 ${q.paper}）",
            q.paper < 2f
        )
    }
}
