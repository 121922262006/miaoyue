package com.dsh.comic.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [HueRef] 的**不变量**。
 *
 * ## 为什么这些必须是测试
 * 这个功能全部是"调阈值"的活，改一个数字就可能让整本书的脸变蓝 —— 而不崩、不报错，
 * 只是难看。下面每一条都对应一次**实测翻车**：
 *
 *  1. **皮肤一个像素都不许动**。这是最要命的一条：肤色和发色在 YCbCr 里
 *     **色相相同**（都 ~135°），只有彩度不同（肤 0.086 / 发 0.18）。
 *     所以"保护皮肤"靠的不是色相，是彩度闸 —— 闸一松（0.06）脸就发青。
 *  2. **白纸一个像素都不许动**。彩度 0，天然在闸外。
 *  3. **涂完亮度不变**。只换色度向量、保留每个像素的 Y —— 发丝的高光暗部全靠它。
 *     换成"连亮度一起换"会把头发涂成一块平色（赛璐璐变成色卡）。
 *  4. **整页色调的页不许动**（高彩占比 > 12%）。31 页那种整页涂红棕的，
 *     转过来会"整个人发绿"。
 *  5. **已经对的页不许动**（色差 < 60°）。模型本来就给对了蓝的页，转一下反而错。
 */
class HueRefTest {

    // 彩页的浅蓝（真书 01 页实测 (137,176,228) 的近似），色相 ≈ 324°
    private val blue = 0xFF89B0E4.toInt()

    // 模型给头发的橙棕（真书 20 页实测均值 232,176,132），色相 ≈ 135°，彩度 0.175
    private val hairWarm = 0xFFE8B084.toInt()

    // 皮肤（真书实测均值 227,200,180），彩度 0.082 —— 在 HI_LO 之下
    private val skin = 0xFFE3C8B4.toInt()

    private val white = 0xFFFFFFFF.toInt()

    private fun cbCr(c: Int): Pair<Float, Float> {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return Pair(
            (-0.168736f * r - 0.331264f * g + 0.5f * b) / 255f,
            (0.5f * r - 0.418688f * g - 0.081312f * b) / 255f,
        )
    }

    private fun hueOf(c: Int): Float {
        val (cb, cr) = cbCr(c)
        return HueRef.degOf(cb, cr)
    }

    private fun chromaOf(c: Int): Float {
        val (cb, cr) = cbCr(c)
        return kotlin.math.hypot(cb, cr)
    }

    private fun lumOf(c: Int): Float {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    /** 造一页：`n` 个像素，前 `warm` 个是暖发色，其余纯白。 */
    private fun page(n: Int, warm: Int, warmColor: Int = hairWarm): IntArray =
        IntArray(n) { if (it < warm) warmColor else white }

    // ------------------------------------------------------------------
    //  角度工具
    // ------------------------------------------------------------------

    @Test
    fun angDiffWrapsAroundZero() {
        assertEquals(20f, HueRef.angDiff(10f, 350f), 0.01f)
        assertEquals(-20f, HueRef.angDiff(350f, 10f), 0.01f)
        assertEquals(0f, HueRef.angDiff(180f, 180f), 0.01f)
        // 结果必须落在 (−180, 180]
        for (a in 0 until 360 step 17) {
            for (b in 0 until 360 step 23) {
                val d = HueRef.angDiff(a.toFloat(), b.toFloat())
                assertTrue("angDiff($a,$b)=$d 越界", d > -180f && d <= 180f)
            }
        }
    }

    // ------------------------------------------------------------------
    //  参考色
    // ------------------------------------------------------------------

    @Test
    fun refComesFromHighChromaNotFromSkinOrPaper() {
        // 彩页：20% 浅蓝（发/衣）+ 20% 皮肤 + 60% 白纸
        val n = 5000
        val px = IntArray(n) {
            when {
                it < n / 5 -> blue
                it < 2 * n / 5 -> skin
                else -> white
            }
        }
        val ref = HueRef.refFrom(px)
        assertNotNull("高彩像素够多，应该能取到参考色", ref)
        // 色相必须落在蓝色区，不能被皮肤（135°）或白纸（彩度 0）拉走
        assertEquals(324f, ref!!.hueDeg, 6f)
        assertTrue("参考色应该偏蓝：${ref.rgb}", (ref.rgb and 0xFF) > ((ref.rgb shr 16) and 0xFF))
    }

    @Test
    fun refIsNullOnAGrayPage() {
        // 纯灰度页（黑白线稿本身）—— 没有高彩像素，不能当基准
        val px = IntArray(5000) { i ->
            val v = (i % 256)
            0xFF000000.toInt() or (v shl 16) or (v shl 8) or v
        }
        assertNull(HueRef.refFrom(px))
    }

    @Test
    fun refIsNullWhenColorIsJustASpeck() {
        // 高彩像素只占 1%（低于 MIN_REF_FRAC=2%）：这是"黑白页上有点彩色点缀"，
        // 拿它当基准会把整本书涂成那个点缀色
        val n = 20000
        assertNull(HueRef.refFrom(page(n, n / 100)))
    }

    // ------------------------------------------------------------------
    //  判定
    // ------------------------------------------------------------------

    @Test
    fun warmHairPageIsApproved() {
        // 5% 暖发色 + 95% 白纸 = 典型的"局部发色"页（真书 20 页 5.8%）
        val st = HueRef.analyze(page(20000, 1000), HueRef.refFromRgb(blue))
        assertNotNull(st)
        assertTrue("应该判定为要涂：${st!!.why}", st.ok)
        assertEquals(135f, st.peakDeg, 8f)
        // 参考 324° − 本页 135° ≈ +189° → 折算 −171°
        assertEquals(-171f, st.deltaDeg, 10f)
    }

    @Test
    fun pageWideTintIsRejected() {
        // 30% 高彩 = 整页色调（真书 31 页 17.2%），转过来会"整个人发绿"
        val st = HueRef.analyze(page(20000, 6000), HueRef.refFromRgb(blue))
        assertNotNull(st)
        assertTrue("整页色调必须挡住", !st!!.ok)
        assertTrue("理由应说明是高彩占比：${st.why}", st.why.contains("整页色调"))
    }

    @Test
    fun alreadyCorrectPageIsRejected() {
        // 模型本来就给对了蓝（色相 ≈ 294°），与彩页只差 30° —— 不该动
        val cyanBlue = 0xFF64BEC8.toInt()
        assertEquals(294f, hueOf(cyanBlue), 6f)
        val st = HueRef.analyze(page(20000, 1000, cyanBlue), HueRef.refFromRgb(blue))
        assertNotNull(st)
        assertTrue("色差只有 30° 时不该动", !st!!.ok)
        assertTrue("理由应说明色差不够：${st.why}", st.why.contains("色差"))
    }

    // ------------------------------------------------------------------
    //  涂色
    // ------------------------------------------------------------------

    @Test
    fun paintingTurnsHairBlueAndKeepsLuma() {
        val row = intArrayOf(hairWarm)
        val before = lumOf(hairWarm)
        val n = HueRef.paintRow(row, HueRef.refFromRgb(blue))
        assertEquals(1, n)
        val out = row[0]
        // 色相搬到彩页那边
        assertEquals(324f, hueOf(out), 8f)
        // 亮度不变（±2 是 YCbCr 往返的量化误差）
        assertEquals(before, lumOf(out), 2f)
        // 通道顺序也看一下：蓝分量最大，红分量最小
        val r = (out shr 16) and 0xFF
        val b = out and 0xFF
        assertTrue("应该变成蓝调：r=$r b=$b", b > r + 40)
    }

    @Test
    fun paintingNeverTouchesSkin() {
        // ★ 最要命的一条。肤色 0.082 彩度在 HI_LO=0.13 之下，必须**逐字节**不变。
        //   踩过的坑：HI_LO 调到 0.06 时脸发青（05 页）。
        val row = intArrayOf(skin)
        assertEquals(0, HueRef.paintRow(row, HueRef.refFromRgb(blue)))
        assertEquals(skin, row[0])
        assertTrue("前提：皮肤彩度应在闸下", chromaOf(skin) < HueRef.HI_LO)
    }

    @Test
    fun paintingNeverTouchesPaper() {
        val row = intArrayOf(white, 0xFFF8F8F8.toInt(), 0xFF101010.toInt())
        assertEquals(0, HueRef.paintRow(row, HueRef.refFromRgb(blue)))
        assertEquals(white, row[0])
        assertEquals(0xFFF8F8F8.toInt(), row[1])
        assertEquals(0xFF101010.toInt(), row[2])
    }

    @Test
    fun paintingKeepsAlphaAndIgnoresTranslucentPixels() {
        // 半透明像素不是页面内容（合成到什么背景上是什么色取决于背景），必须跳过
        val translucent = 0x80E8B084.toInt()
        val row = intArrayOf(translucent)
        assertEquals(0, HueRef.paintRow(row, HueRef.refFromRgb(blue)))
        assertEquals(translucent, row[0])

        val opaque = intArrayOf(hairWarm)
        HueRef.paintRow(opaque, HueRef.refFromRgb(blue))
        assertEquals(0xFF, (opaque[0] ushr 24))
    }

    @Test
    fun paintStrengthRampsAtTheChromaGate() {
        // 彩度刚好压在下界上的像素只被涂一点点（smoothstep 起点），
        // 略高于上沿的像素全涂 —— 这是"没有硬边界"的保证
        val atLo = 0xFFD9B08A.toInt()          // 彩度略高于 HI_LO
        val wellAbove = hairWarm               // 彩度 0.175，远超 HI_HI
        assertTrue(chromaOf(atLo) in HueRef.HI_LO..HueRef.HI_HI)

        val row = intArrayOf(atLo, wellAbove)
        HueRef.paintRow(row, HueRef.refFromRgb(blue))
        val dLo = kotlin.math.abs(hueOf(atLo) - hueOf(row[0]))
        val dHi = kotlin.math.abs(hueOf(wellAbove) - hueOf(row[1]))
        assertTrue("低彩像素的位移应小于高彩像素：$dLo vs $dHi", dLo < dHi)
    }

    // ------------------------------------------------------------------
    //  自适应闸门（真机 0.13.51 首版翻车后加的）
    //
    //  App 管线的彩度比 PC 端低：第 20 页只有 3.45% 的像素到 0.13，
    //  结果"裙子变蓝、头发还是粉的"—— 比不校准更难看（颜色不一致）。
    // ------------------------------------------------------------------

    @Test
    fun gateAdaptsToPageAndNeverFallsBelowSkinSafeLine() {
        // p99 很低的页：闸门必须抬到 GATE_MIN，否则会连皮肤一起涂
        assertEquals(HueRef.GATE_MIN, HueRef.gateLoFor(0.05f), 0.001f)
        // 正常页：跟着 p99 走
        assertEquals(0.50f * 0.22f, HueRef.gateLoFor(0.22f), 0.001f)
        // 极艳的页：封顶，免得闸门被抬到头发之上（0.123 那档真机上就漏了头发）
        assertEquals(HueRef.GATE_MAX, HueRef.gateLoFor(0.40f), 0.001f)
        // 真机第 20 页的实测值：p99 = 0.199 → 必须落到 0.10（那一档头发才变蓝）
        assertEquals(0.10f, HueRef.gateLoFor(0.199f), 0.001f)
    }

    @Test
    fun hairBelowOldThresholdStillGetsPaintedAndSkinDoesNot() {
        // 头发彩度 0.121 —— **低于旧的固定阈值 0.13**，旧版会漏掉它。
        // 皮肤 0.082 在同一页里，必须仍然不动。
        val dimHair = 0xFFDBB496.toInt()
        assertTrue("前提：这是低彩发色", chromaOf(dimHair) < HueRef.HI_LO)
        assertTrue("前提：它仍然比皮肤艳", chromaOf(dimHair) > chromaOf(skin))

        val n = 20000
        val px = IntArray(n) {
            when {
                it < n / 20 -> dimHair        // 5% 发色
                it < n / 10 -> skin           // 5% 皮肤
                else -> white
            }
        }
        val ref = HueRef.refFromRgb(blue)
        val st = HueRef.analyze(px, ref)
        assertNotNull(st)
        assertTrue("应该判定为要涂：${st!!.why}", st.ok)
        assertEquals("闸门应落在 GATE_MIN（p99 太低）", HueRef.GATE_MIN, st.gateLo, 0.001f)
        assertEquals(135f, st.peakDeg, 8f)

        // 涂：发色必须变成蓝，皮肤必须逐字节不变
        val painted = HueRef.paintRow(px, ref, st.gateLo, st.gateLo + HueRef.GATE_SPAN)
        assertEquals("只有发色那一批该被涂", n / 20, painted)
        assertEquals(324f, hueOf(px[0]), 8f)
        assertEquals(skin, px[n / 20])
    }

    // ------------------------------------------------------------------
    //  彩度校准（2026-11-01）：目标统计 / 增益判定 / gainRow 三条不变量
    // ------------------------------------------------------------------

    @Test
    fun chromaTargetMeasuresAuthorVividness() {
        // 半页鲜艳蓝 + 半页白纸：目标 = 蓝像素的平均彩度（白纸被 Y/ch 口径双双排除）
        val px = IntArray(200 * 100)
        java.util.Arrays.fill(px, 0, px.size / 2, blue)
        java.util.Arrays.fill(px, px.size / 2, px.size, 0xFFFFFFFF.toInt())
        val t = HueRef.chromaTargetFrom(px)
        assertNotNull(t)
        assertEquals(chromaOf(blue), t!!, 0.01f)
        // 全灰页 → 不是彩页
        val gray = IntArray(200 * 200) { 0xFF808080.toInt() }
        assertNull(HueRef.chromaTargetFrom(gray))
    }

    @Test
    fun chromaGainJudgementClampsAndSkips() {
        // 缺口 30% → 原样通过
        val st = HueRef.chromaStatsOf(0.10f, 0.13f)
        assertTrue(st.ok)
        assertEquals(1.30f, st.gain, 0.001f)
        // 缺口 4 倍 → 钳在 GAIN_CAP
        val st2 = HueRef.chromaStatsOf(0.05f, 0.20f)
        assertEquals(HueRef.GAIN_CAP, st2.gain, 0.001f)
        // 只差 2% → 跳过（低于 GAIN_SKIP）
        val st3 = HueRef.chromaStatsOf(0.150f, 0.153f)
        assertTrue("微小缺口不该动整页：${st3.why}", !st3.ok)
    }

    @Test
    fun gainRowBoostsChromaKeepsHueProtectsExtremes() {
        val px = intArrayOf(hairWarm, 0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFF808080.toInt())
        val hueBefore = hueOf(px[0])
        val n = HueRef.gainRow(px, 1.5f)
        assertEquals("返回值是**改动**像素数：灰/白/黑被跳过不计", 1, n)
        assertTrue(
            "彩的必须更彩：${chromaOf(px[0])} → ${chromaOf(hairWarm)}",
            chromaOf(px[0]) > chromaOf(hairWarm),
        )
        assertEquals("色相一个度都不许动", hueBefore, hueOf(px[0]), 2f)
        // 亮度近似守恒：浮点域严格不变，但 8-bit 回写每通道 ±0.5 的量化
        // 会把重算亮度最多推 ~0.5 —— 容差给一个 LSB 的量级
        assertEquals("亮度不许变（±1 LSB）", lumOf(hairWarm), lumOf(px[0]), 0.6f)
        // 白纸/黑线/中灰：彩度≈0，必须原样
        assertEquals(0xFFFFFFFF.toInt(), px[1])
        assertEquals(0xFF000000.toInt(), px[2])
        assertEquals(0xFF808080.toInt(), px[3])
    }

    @Test
    fun gainRowAdditiveCapPreventsNeon() {
        // 人造高彩像素：×GAIN_CAP 会被 CH_BOOST_MAX 压住，不许冲出霓虹色
        val vivid = argbLocal(90, 40, 220)
        val ch0 = chromaOf(vivid)
        val px = intArrayOf(vivid)
        HueRef.gainRow(px, HueRef.GAIN_CAP)
        val ch1 = chromaOf(px[0])
        assertTrue(
            "彩度最多加 ${HueRef.CH_BOOST_MAX}：$ch0 → $ch1",
            ch1 <= ch0 + HueRef.CH_BOOST_MAX + 0.005f,
        )
    }

    private fun argbLocal(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}
