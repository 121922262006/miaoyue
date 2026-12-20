package com.dsh.comic.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 准则一在端侧的**不变量**：参考色只能来自书内真彩页的人物主体。
 *
 * 这些用例全部对应用户实际翻过的车：
 *  - 灰度页/红印版权页被当成彩页 → 整本书的基准色是印章红；
 *  - 整页彩度平均把红发和大标题字中和 → 用户反馈「彩页是红发，上色还是黑的」；
 *  - 外扩 12% 把竖排标题吃进参考图（PC 侧已收回到 6%）。
 *
 * 纯 JVM，不依赖 Bitmap/Robolectric：直接造 IntArray 页。
 */
class RefPageTest {

    private val paperWarm = 0xFFF0D7BE.toInt()   // (240,215,190) s=0.196，过真彩页闸
    private val redHair = 0xFFDC2832.toInt()    // (220,40,50)   s=0.706
    private val blueTitle = 0xFF1E46E6.toInt()  // (30,70,230)   s=0.784
    private val white = 0xFFFFFFFF.toInt()

    /** 造一页：淡彩背景 + 中间红发块 + 左上角蓝色标题块。 */
    private fun cover(w: Int = 200, h: Int = 200): IntArray {
        val px = IntArray(w * h) { paperWarm }
        for (y in 60 until 140) {
            for (x in 70 until 130) px[y * w + x] = redHair
        }
        for (y in 5 until 45) {
            for (x in 5 until 45) px[y * w + x] = blueTitle
        }
        return px
    }

    /** 高饱和像素（RGB 极差 > 0.5）的 RGB 平均，用来判断「这一坨到底是什么颜色」。 */
    private fun hiMean(px: IntArray): Triple<Float, Float, Float> {
        var n = 0
        var r = 0.0
        var g = 0.0
        var b = 0.0
        for (c in px) {
            val rr = (c shr 16) and 0xFF
            val gg = (c shr 8) and 0xFF
            val bb = c and 0xFF
            val mx = maxOf(rr, gg, bb)
            val mn = minOf(rr, gg, bb)
            if ((mx - mn) / 255f <= 0.5f) continue
            n++
            r += rr; g += gg; b += bb
        }
        if (n == 0) return Triple(0f, 0f, 0f)
        return Triple((r / n).toFloat(), (g / n).toFloat(), (b / n).toFloat())
    }

    @Test
    fun grayPageIsNotATrueColorPage() {
        val px = IntArray(200 * 200) { i ->
            val v = i % 256
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        assertNull("灰度线稿页不能当彩页基准", RefPage.crop(px, 200, 200))
    }

    @Test
    fun redInkStampPageIsRejectedByMedianSaturation() {
        // 95% 白纸 + 5% 鲜红印章：色块本身很艳，但整页中位饱和为 0。
        // PC 侧踩过：只按「有没有高饱和像素」挑，会把版权页当成人物参考。
        val w = 200
        val h = 200
        val px = IntArray(w * h) { white }
        for (y in 10 until 60) {
            for (x in 10 until 60) if ((x + y) % 3 != 0) px[y * w + x] = 0xFFD01020.toInt()
        }
        assertNull("红印版权页必须被中位饱和闸挡掉", RefPage.crop(px, w, h))
    }

    @Test
    fun subjectCropKeepsRedHairAndDropsHighSaturationTitle() {
        val w = 200
        val h = 200
        val px = cover(w, h)
        val crop = RefPage.crop(px, w, h)
        assertNotNull("淡彩背景 + 人物，应判定为真彩页", crop)
        assertTrue("应命中人物主体而不是整页", crop!!.cropped)
        val box = crop.box!!

        // 框必须包住红发（70,60)-(130,140)，且完全排除左上角蓝色标题 (5,5)-(45,45)
        assertTrue("框左边界应在红发左侧附近：${box[0]}", box[0] <= 70 && box[0] >= 60)
        assertTrue("框上边界应在红发上方附近：${box[1]}", box[1] <= 60 && box[1] >= 50)
        assertTrue("框右边界应盖住红发右侧：${box[2]}", box[2] >= 130 && box[2] <= 145)
        assertTrue("框下边界应盖住红发下侧：${box[3]}", box[3] >= 140 && box[3] <= 155)
        assertTrue("蓝标题绝不能进参考图：x0=${box[0]}", box[0] > 45 || box[1] > 45)

        // 关键：裁切区域里只有红发，整页统计则被蓝标题中和
        val whole = hiMean(px)
        val subj = hiMean(crop.px)
        assertTrue(
            "裁切后基准必须是红（r−b 应 >150）：$subj",
            subj.first - subj.third > 150f,
        )
        assertTrue(
            "整页平均必须被蓝标题明显带偏（r−b <120）：$whole",
            whole.first - whole.third < 120f,
        )
        assertTrue("裁切后应比整页更红：$subj vs $whole", subj.first - subj.third > whole.first - whole.third + 40f)
    }

    @Test
    fun expansionIsSixPercentNotTwelve() {
        val w = 200
        val h = 200
        val crop = RefPage.crop(cover(w, h), w, h)
        assertNotNull(crop)
        val box = crop!!.box!!
        // 红发框 (70,60)-(130,140)：60×80，6% 外扩 = 左 3 / 上 4；12% 会是 7 / 9。
        // 闭运算会让连通域边界浮动 ±2，所以给 ±3 容差。
        assertTrue("左外扩应约 6%：${box[0]}（12% 会是 63 或更小）", box[0] in 64..70)
        assertTrue("上外扩应约 6%：${box[1]}（12% 会是 51 或更小）", box[1] in 53..60)
    }

    @Test
    fun tinySubjectFallsBackToWholePage() {
        val w = 200
        val h = 200
        val px = IntArray(w * h) { paperWarm }
        for (y in 100 until 105) {
            for (x in 100 until 105) px[y * w + x] = redHair
        }
        val crop = RefPage.crop(px, w, h)
        assertNotNull("淡彩背景仍算真彩页", crop)
        assertTrue("主体小于 1% 页面，应退回整页", !crop!!.cropped)
        assertEquals("整页回退时尺寸不变", w * h, crop.px.size)
        assertNull("没有裁切框", crop.box)
    }

    @Test
    fun translucentPixelsAreTreatedAsPaper() {
        val w = 200
        val h = 200
        val px = IntArray(w * h) { paperWarm }
        // 半透明的高饱和像素不是页面内容，不该撑起中位饱和/主体
        val translucent = (0x80 shl 24) or (redHair and 0xFFFFFF)
        for (y in 20 until 120) {
            for (x in 20 until 120) px[y * w + x] = translucent
        }
        val crop = RefPage.crop(px, w, h)
        assertNotNull("半透明区域按纸白算，但背景淡彩仍过闸", crop)
        assertTrue("半透明块不该被当主体：${crop!!.box?.contentToString()}", !crop.cropped)
    }

    @Test
    fun medianSaturationAndHighColorFractionAreReported() {
        val crop = RefPage.crop(cover(), 200, 200)
        assertNotNull(crop)
        assertTrue("中位饱和应 ≈0.196：${crop!!.medianS}", crop.medianS in 0.15f..0.25f)
        // 红发 4800 + 蓝标题 1600 = 6400 / 40000 = 0.16
        assertTrue("高彩占比应 ≈0.16：${crop.hiFrac}", crop.hiFrac in 0.12f..0.20f)
    }

    @Test
    fun subjectScoreIsPositiveOnlyWhenSubjectIsCropped() {
        // 主体分 = 主体连通域的「平均饱和 × √面积」——窗口择优（PaletteStore.refQuality）拿它当「人物」一项。
        val crop = RefPage.crop(cover(), 200, 200)!!
        // 红发 60×80=4800 px、饱和 0.706 → 0.706×√4800 ≈ 49（5×5 闭运算后面积略涨）
        assertTrue("有主体时应带出主体分：${crop.subjectScore}", crop.subjectScore in 30f..80f)

        val tiny = IntArray(200 * 200) { paperWarm }
        for (y in 100 until 105) {
            for (x in 100 until 105) tiny[y * 200 + x] = redHair
        }
        val fallback = RefPage.crop(tiny, 200, 200)!!
        assertTrue("主体太小 → 整页回退", !fallback.cropped)
        assertEquals("整页回退时主体分为 0（择优时不当作「有角色」）", 0f, fallback.subjectScore, 0f)
    }
}
