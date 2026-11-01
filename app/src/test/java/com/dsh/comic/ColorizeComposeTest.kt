package com.dsh.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 贴回（`ColorizeBackend.composeBack` → `composeKeepLuma`）的**质量不变量**。
 *
 * ## 为什么这些必须是测试，而不是"上真机看一眼"
 *
 * 用户 2026-11-01 的反馈是「AI 上色质量有些差」。这类问题的形态是
 * **不崩、不报错、只是难看**，肉眼看一眼也说不清是哪一步坏的：
 *  - 线稿糊 → 以为是模型分辨率不够（其实提高分辨率要 4 倍时间，且不解决）
 *  - 黑线发紫 → 以为是模型把线也上了色（其实是贴回时色度渗到暗部）
 *
 * 真正的原因是**贴回那一步**把 512 的推理结果整张双线性放大，高频信息（线稿）
 * 跟着一起糊。拆成"亮度取原图 + 色度取模型"就好了 —— 但这个改法自己会引入
 * 两个新问题（暗部被染色、灰度级别偏移），所以三条不变量必须钉住：
 *
 *  1. **色度中性 → 逐像素等于原图**。YCbCr 往返不能有任何偏移。
 *     踩过的坑：`(v).toInt()` 截断会把灰 128 变成 127，整页悄悄暗一级，
 *     而这种"每像素差 1"的问题肉眼看**永远**发现不了。
 *  2. **线稿（暗部）不能被染色**。这是"黑线发紫"的回归。
 *  3. **矩形外的原图像素要原样保留**。被裁掉的是白边，不能拿"白底 + 色度"去染。
 *
 * 加上一条几何的：**色度要落在内容区里、且按内容区缩放**（不是从 (0,0) 铺）。
 * 这条以前没测 —— 因为旧实现是整张缩放，天然对齐；改成"只放大色度"以后，
 * 偏移量算错就会整块色移，而肉眼看到的是"颜色位置不对"，很难归因。
 *
 * 像素断言必须有 `GraphicsMode.NATIVE`：LEGACY 模式下 Bitmap/Canvas 是空实现，
 * `drawColor` 不落像素、`getPixel` 恒返回 0，全部用例都会变成假绿。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ColorizeComposeTest {

    private val white = 0xFFFFFFFF.toInt()
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()
    private val midGray = 0xFF808080.toInt()

    private fun solid(w: Int, h: Int, color: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(color)
        return b
    }

    private fun lum(c: Int): Int {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b).toInt()
    }

    /** 两个像素的**逐通道**最大绝对差（0 = 完全一致）。 */
    private fun pixelDiff(a: Int, b: Int): Int = maxOf(
        Math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)),
        Math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)),
        Math.abs((a and 0xFF) - (b and 0xFF)),
    )

    // ------------------------------------------------------------------
    //  不变量 1：色度中性 → 输出必须与原图逐像素一致
    // ------------------------------------------------------------------

    /**
     * ★ 最重要的一条。
     *
     * 源图做成 0..255 的**全灰阶渐变**（每一行一个灰度值），上色结果是一张
     * **纯中性灰**（Cb=Cr=128）的小图。这时候模型等于"什么都没说"，
     * 输出必须**一位不差**地等于原图。
     *
     * 只要 YCbCr 编解码里有一处截断/取整/偏移写错，就会整片偏色或整片变暗 ——
     * 而"整页暗一级"在手机屏幕上和原图并排放都看不出来。
     *
     * ★ 断言必须用**逐通道绝对差**，不能拿"两边各算一次亮度再比"：
     *   第一版就是这么写的，而那个亮度辅助函数自己也在 `toInt()` 截断，
     *   于是 36 和 37 算出来都是 36，差值为 0 —— **测试永远是绿的**。
     *   用变异测试才发现（把 `to255` 改成截断，832 个像素确实变了，用例却通过）。
     *   教训：判"相等"只能用最原始的量，别先做一次有损变换再比。
     */
    @Test
    fun neutralChromaKeepsEveryGrayLevelExactly() {
        val w = 64
        val h = 256
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                px[y * w + x] = (0xFF shl 24) or (y shl 16) or (y shl 8) or y
            }
        }
        src.setPixels(px, 0, w, 0, 0, w, h)

        // 上色结果：中性灰（Cb=Cr=128），尺寸故意比源图小一半
        val colored = solid(32, 128, midGray)

        val out = ColorizeBackend.composeBack(src, colored, null)!!
        val got = IntArray(w * h)
        out.getPixels(got, 0, w, 0, 0, w, h)

        var worst = 0
        var worstAt = ""
        for (i in got.indices) {
            val d = pixelDiff(got[i], px[i])
            if (d > worst) {
                worst = d
                worstAt = "像素 ${i % w},${i / w}：期望 ${Integer.toHexString(px[i])}" +
                    " 实际 ${Integer.toHexString(got[i])}"
            }
        }
        assertEquals(
            "中性色度时输出必须与原图逐像素一致（YCbCr 往返不能有偏移）；最差处 $worstAt",
            0, worst
        )
    }

    // ------------------------------------------------------------------
    //  不变量 2：暗部（线稿）不能被染色
    // ------------------------------------------------------------------

    /**
     * ★ "黑线发紫"的回归。
     *
     * 整页纯黑，上色结果是**高饱和红**。重组公式 `R = Y + 1.402·Cr` 里 Y=0 时
     * 仍然会加色度 —— 不加抑制的话这里会得到 (178,0,0) 的暗红。
     * 而真实漫画里整块黑（黑发、黑西装、分格粗线）到处都是，一旦被染色非常刺眼。
     *
     * 期望：纯黑区域**一位不变**。
     */
    @Test
    fun doesNotTintBlackAreasWithModelChroma() {
        val src = solid(120, 160, 0xFF000000.toInt())
        val colored = solid(60, 80, red)

        val out = ColorizeBackend.composeBack(src, colored, null)!!

        var maxChannel = 0
        var worstAt = ""
        for (y in 0 until out.height step 7) {
            for (x in 0 until out.width step 7) {
                val c = out.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val m = maxOf(r, g, b)
                if (m > maxChannel) {
                    maxChannel = m
                    worstAt = "($x,$y) = R$r G$g B$b"
                }
            }
        }
        assertTrue(
            "纯黑区域不能被上色结果染色（实际最亮处 $worstAt）；" +
                "这说明暗部抑制没生效，黑线会发紫/暗红",
            maxChannel <= 2
        )
    }

    /**
     * 反向约束：抑制**不能过头** —— 中间调（灰 128）必须拿到全额颜色。
     *
     * 上一条如果不加这条，把 `chromaGuard` 写成恒返回 0 也能"通过"，
     * 那样上色功能等于被悄悄关掉。
     */
    @Test
    fun keepsFullChromaInMidtones() {
        val src = solid(120, 160, midGray)
        val colored = solid(60, 80, red)

        val out = ColorizeBackend.composeBack(src, colored, null)!!
        val c = out.getPixel(60, 80)
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        assertTrue("中间调必须拿到全额颜色，实际 R=$r G=$g B=$b", r > 240 && g < 90 && b < 90)
        // 亮度仍取自原图（灰 128）→ 亮红，不是纯红
        assertTrue("亮度该跟着原图（128），实际 $r", r >= 250)
    }

    @Test
    fun chromaGuardIsZeroAtBlackFullAtMidAndMonotonic() {
        assertEquals("纯黑必须完全不加色度", 0f, ColorizeBackend.chromaGuard(0), 1e-6f)
        assertEquals("中间调必须全额加色度", 1f, ColorizeBackend.chromaGuard(128), 1e-6f)
        assertEquals("纯白全额", 1f, ColorizeBackend.chromaGuard(255), 1e-6f)
        var prev = -1f
        for (i in 0..255) {
            val v = ColorizeBackend.chromaGuard(i)
            assertTrue("抑制系数必须随亮度单调不减（$i → $v）", v >= prev)
            assertTrue("抑制系数必须在 0..1（$i → $v）", v in 0f..1f)
            prev = v
        }
    }

    // ------------------------------------------------------------------
    //  线稿锐度：亮度必须来自原图，不能被"放大后的色度图"带糊
    // ------------------------------------------------------------------

    /**
     * ★ 用户反馈的主因："线稿糊"。
     *
     * 源图是 1 像素间隔的黑白竖条纹（相当于最细的排线），上色结果是**一整块均匀的红**。
     *
     *  - 旧实现（整张 RGB 放大）：均匀红放大后还是均匀红，**条纹彻底消失**，
     *    屏幕上看到的就是一片红 —— 这是"排线糊成一团"的极限情形。
     *  - 新实现：亮度取原图，条纹**一位不少地保留**（黑条纹仍是纯黑）。
     *
     * 所以断言"黑条纹的每个像素仍然是 0"就能钉死这条。
     */
    @Test
    fun keepsThinBlackLinesInsteadOfBlurringThemIntoTheColor() {
        val w = 120
        val h = 80
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = if (x % 2 == 0) 0 else 255
                px[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        src.setPixels(px, 0, w, 0, 0, w, h)

        val colored = solid(30, 20, red)          // 1/4 尺寸，均匀红
        val out = ColorizeBackend.composeBack(src, colored, null)!!

        // 黑条纹：必须仍是纯黑（旧实现这里会是 (255,0,0)）
        var worstDark = 0
        for (x in 0 until w step 2) {
            for (y in 0 until h step 9) {
                val c = out.getPixel(x, y)
                val m = maxOf((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
                if (m > worstDark) worstDark = m
            }
        }
        assertTrue("黑条纹必须还是黑的（实际最亮 $worstDark）—— 大于 10 说明线稿被色度糊掉了",
            worstDark <= 10)

        // 白条纹：颜色要落上去（不能整页只剩灰），且亮度仍然很高
        val c = out.getPixel(1, 40)
        assertTrue("白条纹必须拿到颜色，实际 R=${(c shr 16) and 0xFF} G=${(c shr 8) and 0xFF}",
            ((c shr 16) and 0xFF) > 240)
        assertTrue("白条纹的亮度不能掉下来（原图是 255）", lum(c) > 150)
    }

    // ------------------------------------------------------------------
    //  不变量 3：内容区外的原图像素原样保留
    // ------------------------------------------------------------------

    /**
     * 被裁掉的通常是白边，但**不一定是白的**（有的书页底色是米黄/浅灰）。
     * 旧实现漏铺底色会露出透明黑；新实现如果拿"白底 + 色度"去染，会变成彩色边。
     *
     * 这里把内容区外的源像素做成一个**明显的非灰颜色**，断言它一位不变。
     */
    @Test
    fun keepsOriginalPixelsOutsideContentRect() {
        val w = 200
        val h = 260
        val border = 0xFF3366AA.toInt()
        val src = solid(w, h, border)
        Canvas(src).drawRect(
            40f, 60f, 160f, 200f,
            Paint().apply { color = midGray }
        )
        val rect = Rect(40, 60, 160, 200)
        val colored = solid(40, 40, red)

        val out = ColorizeBackend.composeBack(src, colored, rect)!!

        val corners = listOf(0 to 0, w - 1 to 0, 0 to h - 1, w - 1 to h - 1, 100 to 20, 20 to 130)
        for ((x, y) in corners) {
            assertEquals("内容区外 ($x,$y) 的原图像素必须原样保留", border, out.getPixel(x, y))
        }
        // 内容区里必须拿到颜色
        val c = out.getPixel(100, 130)
        assertTrue("内容区里必须上色，实际 R=${(c shr 16) and 0xFF}",
            ((c shr 16) and 0xFF) > 240 && ((c shr 8) and 0xFF) < 90)
    }

    /**
     * ★ 色度必须**按内容区缩放并对齐偏移**，不能从 (0,0) 铺。
     *
     * 上色小图左半红、右半蓝；内容区在 (40,60)-(160,240)。断言：
     *  - 内容区左半偏红、右半偏蓝（说明色度确实铺在内容区里、且被缩放到内容区大小）
     *  - 内容区外仍是原图的白（说明没有整块色移）
     *
     * 如果实现里把 `rect` 的偏移漏了，左半会跑到 (0,60) 附近，这条立刻红。
     */
    @Test
    fun mapsChromaIntoContentRectWithCorrectOffsetAndScale() {
        val w = 200
        val h = 300
        val src = solid(w, h, white)
        Canvas(src).drawRect(40f, 60f, 160f, 240f, Paint().apply { color = midGray })
        val rect = Rect(40, 60, 160, 240)

        val colored = Bitmap.createBitmap(40, 60, Bitmap.Config.ARGB_8888)
        Canvas(colored).apply {
            drawColor(blue)
            drawRect(0f, 0f, 20f, 60f, Paint().apply { color = red })
        }

        val out = ColorizeBackend.composeBack(src, colored, rect)!!

        val left = out.getPixel(60, 150)
        val right = out.getPixel(140, 150)
        val lr = (left shr 16) and 0xFF
        val lg = (left shr 8) and 0xFF
        val lb = left and 0xFF
        val rr = (right shr 16) and 0xFF
        val rb = right and 0xFF
        assertTrue("内容区左半该偏红，实际 R=$lr G=$lg B=$lb", lr > 240 && lb < 90)
        assertTrue("内容区右半该偏蓝，实际 R=$rr B=$rb", rb > 200 && rb - rr > 100)
        assertEquals("内容区外必须还是原图的白", white, out.getPixel(10, 10))
        assertEquals("内容区外必须还是原图的白", white, out.getPixel(10, 290))
    }
}
