package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * [BorderCrop] 算法验收（纯 JVM，不需要 Android）。
 *
 * 对应的真实场景：扫描件四周的白边/黑边、手机截屏的纯色边、全出血彩页（不该裁）。
 */
class BorderCropTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private val red = 0xFFE85C3A.toInt()

    /** 造一张「白底 + 中间一块内容」的图，返回 (pixels, 内容矩形)。 */
    private fun framed(
        w: Int,
        h: Int,
        bg: Int,
        contentLeft: Int,
        contentTop: Int,
        contentW: Int,
        contentH: Int,
        content: Int = black,
        noise: Int = 0,
        rnd: Random = Random(7),
    ): IntArray {
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inContent = x in contentLeft until (contentLeft + contentW) &&
                    y in contentTop until (contentTop + contentH)
                var c = if (inContent) content else bg
                if (noise > 0) {
                    val d = rnd.nextInt(-noise, noise + 1)
                    val r = (((c shr 16) and 0xff) + d).coerceIn(0, 255)
                    val g = (((c shr 8) and 0xff) + d).coerceIn(0, 255)
                    val b = ((c and 0xff) + d).coerceIn(0, 255)
                    c = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                px[y * w + x] = c
            }
        }
        return px
    }

    @Test
    fun cropsWhiteBorderToContent() {
        val w = 200; val h = 200
        // 内容 100x100，四周各 50 白边（50/200 = 25% < 30% 上限）
        val px = framed(w, h, white, 50, 50, 100, 100)
        val r = BorderCrop.detect(px, w, h)
        assertEquals(BorderCrop.Rect(50, 50, 100, 100), r)
    }

    @Test
    fun cropsBlackBorder() {
        val w = 160; val h = 240
        // 黑底 + 中间白内容（条漫常见：黑边）
        val px = framed(w, h, black, 10, 30, 140, 180, content = white)
        val r = BorderCrop.detect(px, w, h)
        assertEquals(BorderCrop.Rect(10, 30, 140, 180), r)
    }

    @Test
    fun toleratesScannerNoise() {
        val w = 200; val h = 200
        val px = framed(w, h, white, 50, 50, 100, 100, noise = 12)
        val r = BorderCrop.detect(px, w, h)
        assertEquals(BorderCrop.Rect(50, 50, 100, 100), r)
    }

    @Test
    fun fullBleedArtIsNotCropped() {
        val w = 120; val h = 120
        val rnd = Random(11)
        val px = IntArray(w * h) { rnd.nextInt() }
        val r = BorderCrop.detect(px, w, h)
        assertEquals(BorderCrop.Rect(0, 0, w, h), r)
    }

    @Test
    fun honorsMaxCropRatio() {
        val w = 200; val h = 200
        // 内容只有中间 40x40，四周 80 白边（40% > 30% 上限）→ 每边最多裁 60
        val px = framed(w, h, white, 80, 80, 40, 40)
        val r = BorderCrop.detect(px, w, h)
        assertEquals(60, r.left)
        assertEquals(60, r.top)
        assertEquals(200 - 60 * 2, r.width)
        assertEquals(200 - 60 * 2, r.height)
    }

    @Test
    fun uniformImageIsLeftAlone() {
        val w = 100; val h = 100
        val px = IntArray(w * h) { white }
        // 整页纯色：裁完只剩不到 1/3 → 判定为异常图，原样返回
        val r = BorderCrop.detect(px, w, h)
        assertEquals(BorderCrop.Rect(0, 0, w, h), r)
    }

    @Test
    fun tinyImageIsUntouched() {
        val px = IntArray(8 * 8) { white }
        assertEquals(BorderCrop.Rect(0, 0, 8, 8), BorderCrop.detect(px, 8, 8))
    }

    @Test
    fun coloredBorderIsDetected() {
        val w = 150; val h = 150
        val px = framed(w, h, red, 25, 25, 100, 100, content = black)
        val r = BorderCrop.detect(px, w, h)
        assertEquals(BorderCrop.Rect(25, 25, 100, 100), r)
    }

    @Test
    fun subsamplingStepKeepsResultAccurate() {
        val w = 200; val h = 200
        val px = framed(w, h, white, 50, 50, 100, 100)
        val r = BorderCrop.detect(px, w, h, BorderCrop.Options(step = 4))
        assertEquals(BorderCrop.Rect(50, 50, 100, 100), r)
    }

    @Test
    fun closeColorHelper() {
        assertTrue(BorderCrop.close(0xFFF0F0F0.toInt(), 0xFFFFFFFF.toInt(), 24))
        assertTrue(!BorderCrop.close(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 24))
    }
}
