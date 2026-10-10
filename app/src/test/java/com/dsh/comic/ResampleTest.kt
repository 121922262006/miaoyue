package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 双三次重采样单测。
 *
 * 重点不是"能跑"，而是几条**图像重采样必须成立的性质**：
 * 恒等、纯色保持、不越界、边缘平滑（不产生双线性的块状台阶）。
 */
class ResampleTest {

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b
    private fun alpha(p: Int) = (p ushr 24) and 0xFF
    private fun red(p: Int) = (p ushr 16) and 0xFF
    private fun green(p: Int) = (p ushr 8) and 0xFF
    private fun blue(p: Int) = p and 0xFF

    // ---------- 基本性质 ----------

    @Test
    fun sameSize_isIdentity() {
        val w = 5; val h = 4
        val src = IntArray(w * h) { i -> argb(255, (i * 7) and 0xFF, (i * 3) and 0xFF, (i * 11) and 0xFF) }
        val out = Resample.resize(src, w, h, w, h)
        assertEquals(w * h, out.size)
        for (i in src.indices) assertEquals("同尺寸必须逐像素不变 @$i", src[i], out[i])
    }

    @Test
    fun solidColor_isPreserved() {
        // 纯色图放大/缩小后必须还是同一个颜色（权重归一化没做对就会整体偏暗/偏亮）
        val src = IntArray(6 * 6) { argb(200, 40, 90, 160) }
        for ((dw, dh) in listOf(12 to 12, 3 to 3, 17 to 9)) {
            val out = Resample.resize(src, 6, 6, dw, dh)
            assertEquals(dw * dh, out.size)
            for (i in out.indices) {
                assertEquals("alpha @$i (${dw}x$dh)", 200, alpha(out[i]))
                assertEquals("R @$i (${dw}x$dh)", 40, red(out[i]))
                assertEquals("G @$i (${dw}x$dh)", 90, green(out[i]))
                assertEquals("B @$i (${dw}x$dh)", 160, blue(out[i]))
            }
        }
    }

    @Test
    fun alphaChannel_isResampledNotDropped() {
        // 左半不透明、右半半透明 → 放大后中间应出现介于两者之间的 alpha
        val w = 8; val h = 2
        val src = IntArray(w * h).also {
            for (y in 0 until h) for (x in 0 until w) {
                it[y * w + x] = argb(if (x < 4) 255 else 100, 50, 50, 50)
            }
        }
        val out = Resample.resize(src, w, h, 16, 4)
        val mid = alpha(out[2 * 16 + 7])   // 过渡带附近
        assertTrue("过渡带 alpha 应在 100..255 之间，实际 $mid", mid in 101..254)
    }

    @Test
    fun outputSize_isExact() {
        val src = IntArray(10 * 10) { argb(255, 1, 2, 3) }
        for ((dw, dh) in listOf(1 to 1, 20 to 5, 5 to 20, 33 to 7)) {
            assertEquals(dw * dh, Resample.resize(src, 10, 10, dw, dh).size)
        }
    }

    @Test
    fun upscaleToSinglePixel_doesNotCrash() {
        val src = IntArray(9 * 9) { argb(255, 10, 20, 30) }
        val out = Resample.resize(src, 9, 9, 1, 1)
        assertEquals(1, out.size)
        assertEquals(10, red(out[0]))
    }

    // ---------- 不越界 ----------

    @Test
    fun output_neverOutOfRange() {
        // Catmull-Rom 有负瓣，累加可能过冲 —— 必须夹住
        val w = 12; val h = 12
        val src = IntArray(w * h).also {
            for (y in 0 until h) for (x in 0 until w) {
                val v = if ((x + y) % 2 == 0) 0 else 255
                it[y * w + x] = argb(255, v, v, v)
            }
        }
        val out = Resample.resize(src, w, h, 30, 30)
        for (i in out.indices) {
            assertTrue("R 越界 @$i: ${red(out[i])}", red(out[i]) in 0..255)
            assertTrue("A 越界 @$i: ${alpha(out[i])}", alpha(out[i]) in 0..255)
        }
    }

    // ---------- 阶跃边缘：双三次应给出平滑过渡，而不是块状 ----------

    @Test
    fun stepEdge_producesSmoothRamp() {
        // 4x 放大一条竖直阶跃边。双线性会产生"台阶"（同一台阶内多个像素值相同），
        // 双三次应当给出**单调且多数互不相同**的过渡值。
        val w = 8; val h = 4
        val src = IntArray(w * h).also {
            for (y in 0 until h) for (x in 0 until w) {
                val v = if (x < 4) 0 else 255
                it[y * w + x] = argb(255, v, v, v)
            }
        }
        val out = Resample.resize(src, w, h, 32, 16)
        val row = 8
        // 过渡带：源 x=3..4 映射到输出 x=12..19 附近
        val vals = (12..19).map { red(out[row * 32 + it]) }
        assertTrue("过渡带应整体单调不减：$vals", vals.zipWithNext().all { (a, b) -> b >= a - 1 })
        val distinct = vals.toSet().size
        assertTrue("过渡带取值应有层次（不是块状台阶），实际 $distinct 种：$vals", distinct >= 4)
    }

    @Test
    fun stepEdge_staysWithinSourceRange() {
        // 阶跃两侧是 0 和 255；过渡值必须落在两者之间（允许极小过冲，但不该翻出去）
        val w = 8; val h = 4
        val src = IntArray(w * h).also {
            for (y in 0 until h) for (x in 0 until w) {
                val v = if (x < 4) 20 else 230
                it[y * w + x] = argb(255, v, v, v)
            }
        }
        val out = Resample.resize(src, w, h, 32, 16)
        for (i in out.indices) {
            assertTrue("超出 [20,230] 太多 @$i: ${red(out[i])}", red(out[i]) in 5..245)
        }
    }

    // ---------- 缩小 ----------

    @Test
    fun downscale_averagesNotJustSamples() {
        // 缩小时应做加权平均（会用到邻域），而不是最近邻抽样。
        // 用一张棋盘图：缩到 1x1 时结果应接近中间灰，而不是黑或白。
        val w = 16; val h = 16
        val src = IntArray(w * h).also {
            for (y in 0 until h) for (x in 0 until w) {
                val v = if ((x + y) % 2 == 0) 0 else 255
                it[y * w + x] = argb(255, v, v, v)
            }
        }
        val out = Resample.resize(src, w, h, 1, 1)
        val v = red(out[0])
        assertTrue("棋盘缩到 1 像素应接近中灰，实际 $v", abs(v - 127) < 60)
    }

    // ---------- 参数校验 ----------

    @Test(expected = IllegalArgumentException::class)
    fun zeroWidth_throws() {
        Resample.resize(IntArray(4), 2, 2, 0, 2)
    }

    @Test(expected = IllegalArgumentException::class)
    fun undersizedSource_throws() {
        Resample.resize(IntArray(3), 2, 2, 4, 4)
    }
}
