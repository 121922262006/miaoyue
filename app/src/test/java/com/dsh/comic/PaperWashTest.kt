package com.dsh.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import com.dsh.comic.color.PaperWash
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 纸白洗白 / 暗部中性化 / 高光洗白（[PaperWash]）的判据与**顺序约定**。
 *
 * ## 为什么顺序要单独立一条测试
 *
 * 这三条机制的参数抄自 PC，抄错了顶多是"效果差一点"，肉眼能看出来。
 * 但**顺序**抄错是"看起来做了其实白做"：洗白先把纸白压到 20%，紧接着跨页色度归一
 * （`k` 上限 1.6）又把它放大回去 —— 成品和没做一模一样，而日志、代码、参数全都对。
 * PC 那边专门给了个 `defer_kill` 开关就是为这个，端侧没有开关，只能靠测试钉住：
 * `composeBack`（公开契约）**必须**吐出带黄的纸白，掩膜交给 `applyKill` 在校准后执行。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaperWashTest {

    private val paperYellow = 0xFFFFF0C8.toInt()   // 模型把纸刷成的暖黄
    private val skinTone = 0xFFE8B98C.toInt()

    private fun solid(w: Int, h: Int, color: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(color)
        return b
    }

    private fun gray(v: Int): Int = (0xFF shl 24) or (v shl 16) or (v shl 8) or v

    private fun spread(c: Int): Int {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    /** 造一片"低分辨率 Cb/Cr"（±0.5 归一化口径），用来喂 [PaperWash.skinMask]。 */
    // ------------------------------------------------------------------
    //  纸白阈值 / 权重
    // ------------------------------------------------------------------

    @Test
    fun paperThresholdFollowsPageP95AndIsClamped() {
        // 全白页：p95 = 255 → 255 − 8 = 247
        assertEquals(247f, PaperWash.paperThreshold(FloatArray(100) { 1f }), 0.01f)
        // 老扫描泛黄页：p95 ≈ 204 → 196（不钳）
        val faded = FloatArray(100) { if (it < 96) 0.8f else 1f }
        assertEquals(196f, PaperWash.paperThreshold(faded), 0.6f)
        // 整页偏暗（p95 = 0.5）：钳到下界 190，不能一路掉到 119
        assertEquals(190f, PaperWash.paperThreshold(FloatArray(50) { 0.5f }), 0.01f)
    }

    @Test
    fun paperWeightRampsInTenLevelsAndNeverGoesNegative() {
        val wt = 247f
        assertEquals("低于 wt−6 完全不是纸白", 0f, PaperWash.paperWeight(200f, wt), 1e-6f)
        assertEquals("刚好到 wt−6 是 0", 0f, PaperWash.paperWeight(241f, wt), 1e-6f)
        assertEquals("半程 0.5", 0.5f, PaperWash.paperWeight(246f, wt), 1e-6f)
        assertEquals("超过 wt 满额", 1f, PaperWash.paperWeight(255f, wt), 1e-6f)
    }

    // ------------------------------------------------------------------
    //  肤色豁免
    // ------------------------------------------------------------------

    @Test
    fun skinMaskExemptsSkinToneButNotPaperOrGray() {
        // 13×1：纸白 / 肤色 / 偏蓝 各占一段，中间留足空档（否则膨胀会把整条都涂成肤色）
        val cb = FloatArray(13)
        val cr = FloatArray(13)
        for (i in 3..5) { cb[i] = (110f - 128f) / 255f; cr[i] = (150f - 128f) / 255f }
        for (i in 8..10) { cb[i] = (150f - 128f) / 255f; cr[i] = (100f - 128f) / 255f }
        val m = PaperWash.skinMask(cb, cr, 13, 1)
        assertTrue("纸白不能算皮肤（实际 ${m[0]}）", m[0] < 0.2f)
        assertTrue("肤色必须被圈住（实际 ${m[4]}）—— 漏了脸就会被洗成惨白", m[4] > 0.6f)
        assertTrue("偏蓝不能算皮肤（实际 ${m[8]}）", m[8] < 0.2f)
        assertTrue("纸白不能算皮肤（实际 ${m[12]}）", m[12] < 0.2f)
    }

    @Test
    fun skinMaskIsDilatedSoFaceEdgesAreProtected() {
        // 单像素肤色被膨胀 + 模糊后，邻居也要有保护（否则脸的边缘一圈被洗白）
        val cb = floatArrayOf(0f, 0f, (110f - 128f) / 255f, 0f, 0f)
        val cr = floatArrayOf(0f, 0f, (150f - 128f) / 255f, 0f, 0f)
        val m = PaperWash.skinMask(cb, cr, 5, 1)
        assertTrue("肤色邻格必须有保护（实际 ${m[1]}）", m[1] > 0.05f)
        assertTrue("肤色邻格必须有保护（实际 ${m[3]}）", m[3] > 0.05f)
    }

    // ------------------------------------------------------------------
    //  暗部中性化
    // ------------------------------------------------------------------

    @Test
    fun darkNeutralLeavesBrightAndStrongChromaAlone() {
        assertEquals("亮于 DN_G 的像素一点不能动", 1f, PaperWash.darkNeutralFactor(200f, 60f), 1e-6f)
        assertEquals("正好在 DN_G 也不能动", 1f, PaperWash.darkNeutralFactor(140f, 60f), 1e-6f)
        assertEquals(
            "暗部里色度够强（真·红发/彩色衣服）必须全额保留",
            1f, PaperWash.darkNeutralFactor(20f, 120f), 1e-6f
        )
    }

    @Test
    fun darkNeutralKillsWeakChromaInShadows() {
        // 亮度 20（几乎全黑）+ 色度 30（模型刷出来的"褐色黑"）→ 完全退回中性
        assertEquals(
            "中等色度的暗部必须退回中性，否则整页发褐",
            0f, PaperWash.darkNeutralFactor(20f, 30f), 1e-6f
        )
        // 色度介于 DN_CM 与 DN_CM+20 之间是过渡带
        val mid = PaperWash.darkNeutralFactor(20f, 65f)
        assertTrue("过渡带必须在 0..1 之间（实际 $mid）", mid > 0.2f && mid < 1f)
    }

    @Test
    fun darkNeutralIsMonotonicInLuminance() {
        var prev = 0f
        for (y in 0..255 step 5) {
            val v = PaperWash.darkNeutralFactor(y.toFloat(), 40f)
            assertTrue("色度固定时，亮度越高保留得越多（$y → $v）", v >= prev - 1e-6f)
            prev = v
        }
    }

    // ------------------------------------------------------------------
    //  洗白强度
    // ------------------------------------------------------------------

    @Test
    fun killAtIgnoresAnythingThatIsNotPaper() {
        assertEquals(
            "亮度 150 的填充区不是纸白，一点不能洗",
            0f, PaperWash.killAt(150f, 247f, 0f, 140f, 10f, 40f), 1e-6f
        )
    }

    @Test
    fun killAtWashesPaperAndExemptsSkin() {
        // 纸白 + 平坦邻域 → 至少拿到 PAPER_WASH
        val paper = PaperWash.killAt(255f, 247f, 0f, 200f, 40f, 40f)
        assertEquals(PaperWash.PAPER_WASH, paper, 1e-6f)
        // 同样亮度但是皮肤 → 完全不动
        assertEquals(
            "皮肤必须豁免（否则脸被洗成惨白）",
            0f, PaperWash.killAt(255f, 247f, 1f, 255f, 5f, 10f), 1e-6f
        )
    }

    @Test
    fun killAtCatchesBrightSpotOnDarkButNotHalftone() {
        // 黑底上的大片亮斑：比邻域亮 135、极差 5（平）→ 高光洗白要命中
        val spot = PaperWash.killAt(235f, 190f, 0f, 100f, 5f, 20f)
        assertEquals(
            "黑底亮斑必须洗（否则反光条被涂成粉/紫）",
            PaperWash.HL_WASH, spot, 1e-6f
        )
        // 同样的亮度但邻域极差 40（网点）→ 只走纸白那一档，不额外加码
        val halftone = PaperWash.killAt(235f, 190f, 0f, 100f, 40f, 20f)
        assertEquals(PaperWash.PAPER_WASH, halftone, 1e-6f)
    }

    // ------------------------------------------------------------------
    //  执行：applyKill
    // ------------------------------------------------------------------

    @Test
    fun applyKillWhitesOutMaskedPixelsAndLeavesOthersExactly() {
        val w = 8
        val h = 2
        val bmp = solid(w, h, paperYellow)
        val before = bmp.getPixel(0, 0)
        val kill = ByteArray(w * h)
        // 第 0 行左半洗白，其余不动
        for (x in 0 until w / 2) kill[x] = 255.toByte()

        PaperWash.applyKill(bmp, kill, w, h)

        assertEquals("kill=255 必须变成纯白", 0xFFFFFFFF.toInt(), bmp.getPixel(0, 0))
        assertEquals(
            "kill=0 的像素必须一位不差（洗白不能顺带改整页）",
            before, bmp.getPixel(w - 1, 0)
        )
        assertEquals("没标记的行必须原样", before, bmp.getPixel(0, 1))
    }

    @Test
    fun applyKillWithZeroMaskIsIdentity() {
        val bmp = solid(16, 16, paperYellow)
        val before = bmp.getPixel(8, 8)
        PaperWash.applyKill(bmp, ByteArray(16 * 16), 16, 16)
        assertEquals("全零掩膜必须是恒等变换", before, bmp.getPixel(8, 8))
    }

    // ------------------------------------------------------------------
    //  ★ 顺序约定：洗白必须推迟到跨页色度归一之后
    // ------------------------------------------------------------------

    /**
     * ★ 这条钉的是**顺序**，不是效果。
     *
     * 用一页亮度 235 的纸（低于 `PAPER_LO=0.95`，所以现有纸白保护**不管**它），
     * 模型把它刷成暖黄。`composeBack` 是贴回阶段的公开契约，它**必须**把黄色原样交出来 ——
     * 因为真正的洗白由 `applyKill` 在 `bookCalibrate` 之后执行。
     *
     * 如果哪天有人图省事把 `kill` 直接乘进 `composeKeepLuma`，这条会红：
     * 那时纸白先被压到 20%，紧接着彩度增益 `k` 又把它放大回去，等于白做。
     */
    @Test
    fun composeBackDefersPaperWashInsteadOfApplyingItInline() {
        val src = solid(120, 160, gray(235))
        val out = ColorizeBackend.composeBack(src, solid(60, 80, paperYellow), null)!!
        val c = out.getPixel(60, 80)
        assertTrue(
            "贴回阶段不能自己洗白（实际 ${Integer.toHexString(c)}，色差 ${spread(c)}）—— " +
                "洗白必须由 applyKill 在校准之后执行，否则会被色度归一放大回去",
            spread(c) > 10
        )
    }

    /**
     * 上一条的对照：同样的页，[PaperWash.killAt] 确实判定"该洗"。
     *
     * 两条合起来才有意义 —— 只有上一条，把 `killAt` 写成恒返回 0 也能过。
     */
    @Test
    fun thatSamePageIsIndeedJudgedAsPaperToWash() {
        // 亮度 235 的整页 → p95 = 235 → wt = 227 → w = (235−221)/10 = 1
        val k = PaperWash.killAt(235f, 227f, 0f, 235f, 0f, 12f)
        assertTrue("亮度 235 的纸白必须被判为可洗（实际 $k）", k > 0.7f)
    }
}
