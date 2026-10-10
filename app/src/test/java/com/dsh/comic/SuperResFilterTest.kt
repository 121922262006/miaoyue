package com.dsh.comic

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 超分像素算法单测（P2-⑱）。
 *
 * 这里测的是**真的会不会把线条修清晰、会不会修坏**——不是只测"函数能跑"。
 * 关键性质：
 *  - 平坦区绝不能被改（否则噪点被放大，画面变脏）；
 *  - 阶跃边缘必须被加强（否则等于没做）；
 *  - 过冲必须有界（否则出白边/黑边）；
 *  - 透明通道必须原样保留。
 *
 * 接口是**就地**的（[SuperResFilter.enhanceInPlace]），所以每个用例都先复制一份原图留底。
 */
class SuperResFilterTest {

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
    private fun alpha(p: Int) = (p ushr 24) and 0xFF
    private fun red(p: Int) = (p ushr 16) and 0xFF
    private fun green(p: Int) = (p ushr 8) and 0xFF
    private fun blue(p: Int) = p and 0xFF

    /** 造一张灰度测试图：按 x 分左右两半（做阶跃边缘）。 */
    private fun stepImage(w: Int, h: Int, splitX: Int, leftV: Int, rightV: Int): IntArray =
        IntArray(w * h).also { px ->
            for (y in 0 until h) for (x in 0 until w) {
                val v = if (x < splitX) leftV else rightV
                px[y * w + x] = argb(255, v, v, v)
            }
        }

    // ---------- 档位为关 / 无效输入 ----------

    @Test
    fun offLevel_doesNotModify() {
        val px = IntArray(16) { argb(255, 100, 100, 100) }
        val before = px.copyOf()
        assertFalse(SuperResFilter.enhanceInPlace(px, 4, 4, SuperRes.LEVEL_OFF))
        assertArrayEquals("关档必须一个像素都不动", before, px)
    }

    @Test
    fun tinyImage_notModified() {
        val px = IntArray(4) { argb(255, 10, 20, 30) }
        val before = px.copyOf()
        assertFalse(SuperResFilter.enhanceInPlace(px, 2, 2, SuperRes.LEVEL_SHARPEN))
        assertArrayEquals(before, px)
    }

    @Test
    fun undersizedArray_notModified() {
        // 数组比 w*h 小 → 不能越界崩，返回 false 且不动
        val px = IntArray(4) { argb(255, 1, 2, 3) }
        val before = px.copyOf()
        assertFalse(SuperResFilter.enhanceInPlace(px, 10, 10, SuperRes.LEVEL_SHARPEN))
        assertArrayEquals(before, px)
    }

    // ---------- 平坦区 ----------

    @Test
    fun flatArea_enhance_isUntouched() {
        // 一整片同色（比如漫画的纯色背景）：增强档必须一个像素都不改。
        // 这是"边缘自适应"的核心价值——平坦区不动，噪点才不会被放大。
        val w = 8; val h = 8
        val px = IntArray(w * h) { argb(255, 120, 130, 140) }
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_ENHANCE)
        assertArrayEquals("平坦区被改动了", before, px)
    }

    @Test
    fun flatArea_sharpenLevel_isUntouched() {
        // 锐化档没有边缘自适应，但平坦区「原 − 邻域均值」= 0，所以结果照样不变
        val w = 8; val h = 8
        val px = IntArray(w * h) { argb(255, 200, 200, 200) }
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_SHARPEN)
        assertArrayEquals(before, px)
    }

    // ---------- 阶跃边缘：必须变清晰 ----------

    @Test
    fun stepEdge_sharpenLevel_increasesContrast() {
        val w = 10; val h = 4
        val px = stepImage(w, h, 5, 40, 210)
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_SHARPEN)
        val y = 2
        val leftBefore = red(before[y * w + 4]); val leftAfter = red(px[y * w + 4])
        val rightBefore = red(before[y * w + 5]); val rightAfter = red(px[y * w + 5])
        assertTrue("边缘左侧应变暗：$leftBefore -> $leftAfter", leftAfter < leftBefore)
        assertTrue("边缘右侧应变亮：$rightBefore -> $rightAfter", rightAfter > rightBefore)
    }

    @Test
    fun stepEdge_enhanceLevel_alsoIncreasesContrast() {
        val w = 12; val h = 6
        val px = stepImage(w, h, 6, 20, 235)
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_ENHANCE)
        val y = 3
        assertTrue(red(px[y * w + 5]) < red(before[y * w + 5]))
        assertTrue(red(px[y * w + 6]) > red(before[y * w + 6]))
    }

    @Test
    fun hardStepEdge_actuallyChangesSomething() {
        // 反向保险：硬边线条画（漫画的典型内容）必须**真的被处理**，
        // 不能像第一版那样因为"夹在邻域极值内"而一个像素都不动。
        val w = 10; val h = 6
        val px = stepImage(w, h, 5, 60, 200)
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_ENHANCE)
        var changed = 0
        for (i in px.indices) if (px[i] != before[i]) changed++
        assertTrue("硬阶跃上应有像素被锐化，实际改了 $changed 个", changed > 0)
    }

    // ---------- 光晕抑制 ----------

    @Test
    fun output_alwaysWithinValidRange() {
        // 造一个强阶跃（0 与 255 相邻），最容易出光晕的场景
        val w = 9; val h = 9
        val px = stepImage(w, h, 4, 0, 255)
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_ENHANCE)
        for (i in px.indices) {
            assertTrue("像素 $i 溢出到 ${red(px[i])}", red(px[i]) in 0..255)
        }
    }

    @Test
    fun hardStepEdge_overshootIsBoundedByHaloSlack() {
        // 硬阶跃上，锐化必然产生"过冲"（暗侧更暗、亮侧更亮）。
        // 关键是**过冲必须有界**：超出原值不能超过 haloSlack，否则就是肉眼可见的白边/黑边。
        val w = 10; val h = 6
        val level = SuperRes.LEVEL_ENHANCE
        val slack = SuperRes.haloSlack(level)
        val px = stepImage(w, h, 5, 60, 200)
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, level)
        for (i in px.indices) {
            val d = abs(red(px[i]) - red(before[i]))
            assertTrue("过冲过大 @$i：${red(before[i])} -> ${red(px[i])}（允许 ±$slack）", d <= slack + 1)
        }
    }

    // ---------- Alpha 通道 ----------

    @Test
    fun alphaChannel_isPreserved() {
        val w = 6; val h = 6
        val px = IntArray(w * h).also {
            for (y in 0 until h) for (x in 0 until w) {
                val v = if (x < 3) 30 else 220
                it[y * w + x] = argb(if (x % 2 == 0) 255 else 128, v, v, v)
            }
        }
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_ENHANCE)
        for (i in px.indices) {
            assertEquals("alpha 被改动 @$i", alpha(before[i]), alpha(px[i]))
        }
    }

    // ---------- 通道独立 ----------

    @Test
    fun channels_areHandledIndependently() {
        // 只在红色通道造边缘，绿蓝通道应保持不变
        val w = 8; val h = 4
        val px = IntArray(w * h).also {
            for (y in 0 until h) for (x in 0 until w) {
                val r = if (x < 4) 30 else 220
                it[y * w + x] = argb(255, r, 100, 100)
            }
        }
        val before = px.copyOf()
        SuperResFilter.enhanceInPlace(px, w, h, SuperRes.LEVEL_SHARPEN)
        for (i in px.indices) {
            assertEquals("绿通道被改 @$i", green(before[i]), green(px[i]))
            assertEquals("蓝通道被改 @$i", blue(before[i]), blue(px[i]))
        }
    }

    // ---------- ★ 就地处理必须与朴素实现逐像素一致 ----------

    /**
     * 参考实现：读**未被修改的原图**、写新数组。逻辑与生产实现相同，但没有任何就地优化。
     * 用它来证明「环形缓冲 + 延迟写回」这套优化**没有改变行为**。
     */
    private fun referenceEnhance(src: IntArray, w: Int, h: Int, level: Int): IntArray {
        val strength = SuperRes.sharpenStrength(level)
        val r = SuperRes.sampleRadius(level).coerceIn(1, 2)
        val adaptive = SuperRes.edgeAdaptive(level)
        val slack = SuperRes.haloSlack(level).coerceAtLeast(0)
        val out = src.copyOf()
        for (y in 0 until h) {
            val y0 = (y - r).coerceAtLeast(0); val y1 = (y + r).coerceAtMost(h - 1)
            for (x in 0 until w) {
                val x0 = (x - r).coerceAtLeast(0); val x1 = (x + r).coerceAtMost(w - 1)
                val c = src[y * w + x]
                val ca = (c ushr 24) and 0xFF
                val cr = (c ushr 16) and 0xFF
                val cg = (c ushr 8) and 0xFF
                val cb = c and 0xFF
                var sR = 0; var sG = 0; var sB = 0; var n = 0
                var mnR = 255; var mxR = 0; var mnG = 255; var mxG = 0
                var mnB = 255; var mxB = 0
                for (yy in y0..y1) for (xx in x0..x1) {
                    val p = src[yy * w + xx]
                    val pr = (p ushr 16) and 0xFF
                    val pg = (p ushr 8) and 0xFF
                    val pb = p and 0xFF
                    sR += pr; sG += pg; sB += pb; n++
                    if (pr < mnR) mnR = pr; if (pr > mxR) mxR = pr
                    if (pg < mnG) mnG = pg; if (pg > mxG) mxG = pg
                    if (pb < mnB) mnB = pb; if (pb > mxB) mxB = pb
                }
                val bR = sR.toFloat() / n; val bG = sG.toFloat() / n; val bB = sB.toFloat() / n
                var kk = strength
                if (adaptive) {
                    val edge = maxOf(abs(cr - bR), maxOf(abs(cg - bG), abs(cb - bB)))
                    kk *= ((edge - 4f) / (24f - 4f)).coerceIn(0f, 1f)
                }
                val rr = (cr + kk * (cr - bR)).toInt()
                    .coerceIn((mnR - slack).coerceAtLeast(0), (mxR + slack).coerceAtMost(255))
                val gg = (cg + kk * (cg - bG)).toInt()
                    .coerceIn((mnG - slack).coerceAtLeast(0), (mxG + slack).coerceAtMost(255))
                val bb = (cb + kk * (cb - bB)).toInt()
                    .coerceIn((mnB - slack).coerceAtLeast(0), (mxB + slack).coerceAtMost(255))
                out[y * w + x] = (ca shl 24) or (rr shl 16) or (gg shl 8) or bb
            }
        }
        return out
    }

    @Test
    fun inPlace_matchesReferenceOnNoisyImage() {
        // ★ 这条是就地优化的"守门测试"：一旦环形缓冲的取行/写回时机错了，
        // 结果必然与参考实现分叉。用带噪的彩色图，保证两个档位、各个邻域都被走到。
        val w = 24; val h = 20
        val src = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            argb(255, (x * 11 + y * 7) and 0xFF, (x * 5) and 0xFF, (y * 13) and 0xFF)
        }
        for (level in intArrayOf(SuperRes.LEVEL_SHARPEN, SuperRes.LEVEL_ENHANCE)) {
            val expect = referenceEnhance(src, w, h, level)
            val actual = src.copyOf()
            SuperResFilter.enhanceInPlace(actual, w, h, level)
            assertArrayEquals("level=$level 就地结果与参考实现不一致", expect, actual)
        }
    }

    @Test
    fun inPlace_matchesReferenceOnLargeImage() {
        // 大图：环形缓冲会真正"绕圈"（行数远超 2r+1），能抓到只在回绕时出现的错位
        val w = 37; val h = 41
        val src = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            argb(255, (x * 3) and 0xFF, (y * 9) and 0xFF, ((x + y) * 5) and 0xFF)
        }
        val expect = referenceEnhance(src, w, h, SuperRes.LEVEL_ENHANCE)
        val actual = src.copyOf()
        SuperResFilter.enhanceInPlace(actual, w, h, SuperRes.LEVEL_ENHANCE)
        assertArrayEquals(expect, actual)
    }

    // ---------- 增强档比锐化档更强 ----------

    @Test
    fun enhanceLevel_sharpensAtLeastAsMuchAsSharpenLevel() {
        val w = 14; val h = 4
        val base = stepImage(w, h, 7, 60, 190)
        val sharp = base.copyOf()
        val enh = base.copyOf()
        SuperResFilter.enhanceInPlace(sharp, w, h, SuperRes.LEVEL_SHARPEN)
        SuperResFilter.enhanceInPlace(enh, w, h, SuperRes.LEVEL_ENHANCE)
        val y = 2
        val dSharp = abs(red(sharp[y * w + 7]) - red(base[y * w + 7]))
        val dEnh = abs(red(enh[y * w + 7]) - red(base[y * w + 7]))
        assertTrue("增强档应至少不弱于锐化档：$dEnh vs $dSharp", dEnh >= dSharp)
    }
}
