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
     *
     * ★ 2026-11-01 改：亮条纹从 255 改成 **200**。
     *   加了纸白保护（[ColorizeBackend.PAPER_LO]）以后，纯白会被**故意**收掉色度 ——
     *   原来的断言 `R > 240` 对"纯白"和"被染红的白"**都成立**，用例会变成假绿。
     *   200 低于纸白阈值（242），必须拿到颜色，而且断言改成看 `R - B`（红蓝差），
     *   纯白时它是 0，染上红才会拉开。
     */
    @Test
    fun keepsThinBlackLinesInsteadOfBlurringThemIntoTheColor() {
        val w = 120
        val h = 80
        val lit = 200
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = if (x % 2 == 0) 0 else lit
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

        // 亮条纹：必须真的被染红（R 明显高于 B），不能只是"亮度还在"
        val c = out.getPixel(1, 40)
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        assertTrue("亮条纹必须拿到红色（实际 R=$r G=$g B=$b）—— R-B=${r - b} 太小说明没上色",
            r - b > 60)
        assertTrue("亮条纹的亮度不能掉下来（原图是 $lit，实际 $r）", r >= lit)
        assertTrue("绿通道不该被抬起来（实际 G=$g）", g < r - 40)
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

    // ------------------------------------------------------------------
    //  不变量 4：纸白保护 —— 纯白不能被染色
    // ------------------------------------------------------------------

    /**
     * ★ "对话框变奶黄 / 白衬衫变淡粉 / 脸上的白变成黄晕"的回归。
     *
     * 用户 2026-11-01 说上色"廉价"，PC 上 7 倍放大逐块看，最刺眼的一条就是这个：
     * 模型在**本来就纯白**的区域也涂了一层色度。真实上色里纸就是白的。
     *
     * 这里整页纯白、模型给高饱和红 —— 输出必须几乎仍是纯白。
     * 断的是**逐通道色差**（max-min），纯白时它是 0，被染色时立刻拉开。
     */
    @Test
    fun doesNotTintPaperWhiteWithModelChroma() {
        val src = solid(120, 160, white)
        val colored = solid(60, 80, red)

        val out = ColorizeBackend.composeBack(src, colored, null)!!

        var worst = 0
        var worstAt = ""
        for (y in 0 until out.height step 5) {
            for (x in 0 until out.width step 5) {
                val c = out.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val spread = maxOf(r, g, b) - minOf(r, g, b)
                if (spread > worst) {
                    worst = spread
                    worstAt = "($x,$y) = R$r G$g B$b"
                }
            }
        }
        assertTrue(
            "纯白区域不能被上色结果染色（最差处 $worstAt，色差 $worst）—— " +
                "大于 6 说明纸白保护没生效，对话框/白衬衫会变成奶黄色",
            worst <= 6
        )
    }

    /**
     * 反向约束：纸白保护**不能过头**。
     *
     * 亮度 240（0.941）低于阈值 0.95，还不该开始削 —— 这类"浅灰底/浅色衣服"
     * 在漫画里到处都是，削掉就等于把颜色抹了。
     *
     * 上一条如果不加这条，把系数写成"亮度 > 200 就归零"也能通过。
     */
    @Test
    fun keepsColorOnLightGrayJustBelowThePaperThreshold() {
        val lightGray = 0xFFF0F0F0.toInt()      // 240 / 255 = 0.941 < 0.95
        val src = solid(120, 160, lightGray)
        val colored = solid(60, 80, red)

        val out = ColorizeBackend.composeBack(src, colored, null)!!
        val c = out.getPixel(60, 80)
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        assertTrue(
            "浅灰（240）还不该被纸白保护削掉颜色，实际 R=$r G=$g B=$b —— R-B=${r - b} 太小",
            r - b > 60
        )
        assertTrue("绿通道不该被抬起来（实际 G=$g）", g < r - 40)
    }

    // ------------------------------------------------------------------
    //  不变量 7：纯白页的**空间**纸白保护
    // ------------------------------------------------------------------

    /**
     * 纯白页：纸要削干净，**被围住的纯白要保住颜色**。
     *
     * 构造：800×800 全白，中间一个黑框围出一块白（= 纯白皮肤 / 白衬衫），
     * 模型给整张图涂纯红。
     *
     * 期望：框外（连通到页边的纸）削干净；框内（被线条围住的白）保住颜色。
     *
     * ## 这条钉的是什么
     *
     * 现状的纸白保护只看亮度，而**纯白填充的皮肤在数值上就是纸**（都是 255），
     * 于是数字线稿/webtoon 这类大面积纯白的页整页被抹平 —— 用户说的
     * "上了色跟没上一样"。PC 实测 16 页数字线稿：脸部彩度只剩模型输出的 16%。
     *
     * 亮度维上无解（p99 自适应会让纸和皮肤一起逃出保护；彩度感知在真扫描页上
     * 会把纸染色），只有**连通性**能分开它们 —— 这条用例就是它的最小复现。
     *
     * 反例：如果哪天有人把 `PaperMask` 换成"整页纯白就不削"，
     * `outside` 会立刻被染色，这条会红。
     */
    @Test
    fun keepsColorInsideEnclosedWhiteButClearsConnectedPaper() {
        val n = 800
        val src = solid(n, n, white)
        val stroke = Paint().apply {
            color = 0xFF000000.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 4f
            isAntiAlias = false          // 抗锯齿会造出灰边，让"是不是纸"变得模棱两可
        }
        Canvas(src).drawRect(260f, 260f, 540f, 540f, stroke)

        val out = ColorizeBackend.composeBack(src, solid(100, 100, red), null)!!

        fun spread(c: Int): Int {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            return maxOf(r, g, b) - minOf(r, g, b)
        }
        val inside = out.getPixel(400, 400)
        val outside = out.getPixel(40, 40)
        assertTrue(
            "被线条围住的纯白（纯白皮肤/白衬衫）必须保住颜色 —— " +
                "实际色差 ${spread(inside)}（$inside），小于 60 说明连通域掩膜没生效，" +
                "纯白页会被整页抹平",
            spread(inside) > 60
        )
        assertTrue(
            "连通到页边的纸必须削干净 —— 实际色差 ${spread(outside)}（$outside），" +
                "大于 6 说明纸被染色了",
            spread(outside) <= 6
        )
    }

    /**
     * 页面级开关：**白占比不够就完全退回现状**。
     *
     * 真扫描页的皮肤带网点灰，本来就不在「纯白」里 —— 这套机制对它没用，
     * 硬启用只会让气泡/高光染色（实测亮平区涨 31%）。
     *
     * 实测分布：真书 5 页 0.357~0.679，数字线稿 0.796~0.943，阈值 0.85 两边都留了余量。
     */
    @Test
    fun paperMaskGatesOnWhiteFraction() {
        val n = 400
        val all = solid(n, n, white)
        assertTrue(
            "整页纯白必须启用掩膜（whiteFrac=1.0）",
            com.dsh.comic.color.PaperMask.build(all, Rect(0, 0, n, n)) != null
        )

        val half = solid(n, n, white)
        Canvas(half).drawRect(
            0f, 200f, n.toFloat(), n.toFloat(),
            Paint().apply { color = 0xFF000000.toInt() }
        )
        assertTrue(
            "白占比 0.5 的页必须不启用掩膜（真扫描页在这个区间），" +
                "否则气泡/高光会被染色",
            com.dsh.comic.color.PaperMask.build(half, Rect(0, 0, n, n)) == null
        )
    }

    // ------------------------------------------------------------------
    //  不变量 5：导向滤波 —— 引导必须真的参与
    // ------------------------------------------------------------------

    /** 把 0..255 的灰度做成不透明像素。 */
    private fun gray(v: Int): Int = (0xFF shl 24) or (v shl 16) or (v shl 8) or v

    /**
     * 造一张"上色结果"：左半红、右半蓝（色度阶跃在正中间）。
     */
    private fun halfRedHalfBlue(w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawColor(blue)
            drawRect(0f, 0f, w / 2f, h.toFloat(), Paint().apply { color = red })
        }
        return b
    }

    /**
     * 沿中线量「红→蓝过渡带有多宽」（R-B 落在 30%~70% 之间的列数）。
     * 越窄 = 色度边界越锐 = 越贴合线稿。整行一个颜色时返回 [n]（没有过渡可言）。
     */
    private fun transitionWidth(out: Bitmap): Int {
        val s = chromaProfile(out)
        val lo = s.min()
        val hi = s.max()
        if (hi - lo < 20) return out.width
        val a = lo + (hi - lo) * 0.3f
        val b = lo + (hi - lo) * 0.7f
        return s.count { it in a.toInt()..b.toInt() }
    }

    /** 中线上的「红 - 蓝」剖面（红为正、蓝为负，与亮度无关）。 */
    private fun chromaProfile(out: Bitmap): IntArray {
        val y = out.height / 2
        val s = IntArray(out.width)
        for (x in 0 until out.width) {
            val c = out.getPixel(x, y)
            s[x] = ((c shr 16) and 0xFF) - (c and 0xFF)
        }
        return s
    }

    /** 色度跳变最剧烈的那一列 —— 就是"色度边界"的位置。 */
    private fun sharpestColumn(out: Bitmap): Int {
        val s = chromaProfile(out)
        var best = 0
        var at = 0
        for (x in 0 until s.size - 1) {
            val d = Math.abs(s[x + 1] - s[x])
            if (d > best) { best = d; at = x }
        }
        return at
    }

    /**
     * ★ 引导必须真的被用上：**同一张上色结果，源图的明暗结构不同，输出必须不同**。
     *
     * 这条挡的是"把 `q` 写成 `b`"（只做平滑、根本没用引导）的退化 ——
     * 那种实现下，上面所有"线稿没糊""白纸没染色"的用例**依然全绿**，
     * 因为亮度本来就来自原图、纸白保护也不依赖引导。只有这条会红。
     *
     * 构造：上色结果左红右蓝（色度阶跃在正中，对应全页 x=48）。
     *  - A 页：整页均匀中灰 → 引导平坦 → 没有边缘可吸，色度按均值滤波摊开（过渡带宽）；
     *  - B 页：左灰 100 / 右灰 160，阶跃**正好落在色度阶跃上** → 引导有边缘 →
     *    色度过渡被吸附到这条边缘上（过渡带窄、跳变位置回到 x≈48）。
     */
    @Test
    fun lumaGuideSharpensChromaTransitionAtAnEdge() {
        val w = 96
        val h = 96
        val edge = 48
        val colored = halfRedHalfBlue(24, 24)
        // ★ 必须**先**复制：composeBack 会接管并回收传入的位图（所有权约定见它的注释）
        val colored2 = Bitmap.createBitmap(colored)

        val flat = solid(w, h, midGray)
        val stepped = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(stepped).apply {
            drawColor(gray(100))
            drawRect(edge.toFloat(), 0f, w.toFloat(), h.toFloat(), Paint().apply { color = gray(160) })
        }

        val outFlat = ColorizeBackend.composeBack(flat, colored, null)!!
        val outStep = ColorizeBackend.composeBack(stepped, colored2, null)!!

        val wFlat = transitionWidth(outFlat)
        val wStep = transitionWidth(outStep)
        assertTrue(
            "引导有边缘时必须把色度过渡收窄（$wStep 列 vs 平坦时 $wFlat 列）—— " +
                "若两者相等，说明导向滤波根本没用到引导（退化成均值平滑）",
            wStep < wFlat
        )

        // 收窄不能靠"整页涂平"：两端必须仍然饱和
        val l = outStep.getPixel(6, h / 2)
        val r = outStep.getPixel(w - 6, h / 2)
        val lr = (l shr 16) and 0xFF
        val lb = l and 0xFF
        val rr = (r shr 16) and 0xFF
        val rb = r and 0xFF
        assertTrue("左端必须仍是饱和红（实际 R=$lr B=$lb）", lr - lb > 150)
        assertTrue("右端必须仍是饱和蓝（实际 R=$rr B=$rb）", rb - rr > 100)

        // ★ 最关键的一条：色度跳变要**落到源图的亮度阶跃上**
        val at = sharpestColumn(outStep)
        assertTrue(
                "色度跳变必须落在源图的亮度阶跃（x=$edge）附近，实际在 x=$at —— " +
                "差得远说明色度边界没被吸附到线稿上，这就是「廉价感」的来源",
            Math.abs(at - edge) <= 4
        )
    }

    /**
     * 引导平坦时**不能把颜色洗掉**。
     *
     * 没有边缘可吸时，正确行为是 `a = 0`、`q = 局部均值` —— 颜色原样保留。
     * 如果实现里 `a` 被算成一个非零常数，`q = a·Y + b` 会跟着亮度走，
     * 整页的颜色被"重画"成另一套（PC 端把半径调到 r=20 就能看到这个退化：
     * `meanC` 掉 4.5%、`corr` 掉到 0.865）。
     *
     * 这里断言：整页均匀中灰、上色结果左红右蓝 → 两侧都必须**饱和**，
     * 即远离边界的地方不能被冲淡。
     */
    @Test
    fun flatGuideDoesNotWashOutColor() {
        val w = 96
        val h = 96
        val colored = halfRedHalfBlue(24, 24)
        val out = ColorizeBackend.composeBack(solid(w, h, midGray), colored, null)!!

        val left = out.getPixel(6, h / 2)
        val right = out.getPixel(w - 6, h / 2)
        val lr = (left shr 16) and 0xFF
        val lb = left and 0xFF
        val rr = (right shr 16) and 0xFF
        val rb = right and 0xFF
        assertTrue("远离边界处必须仍是饱和红（实际 R=$lr B=$lb）", lr - lb > 150)
        assertTrue("远离边界处必须仍是饱和蓝（实际 R=$rr B=$rb）", rb - rr > 100)
    }

    // ------------------------------------------------------------------
    //  不变量 6：线条去色 —— 中灰的线不能被上色
    // ------------------------------------------------------------------

    /** 三通道色差（max-min）。灰阶时是 0，被染色就拉开。 */
    private fun spread(c: Int): Int {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return maxOf(r, g, b) - minOf(r, g, b)
    }

    /** 红蓝差（只对"红"这一种色度有意义，且纯灰时为 0）。 */
    private fun redBlue(c: Int): Int = ((c shr 16) and 0xFF) - (c and 0xFF)

    /**
     * ★ "白脸 + 橙色轮廓线"的回归。
     *
     * 纸白保护把皮肤漂成纯白之后，模型涂在**轮廓线**上的肤色成了脸上唯一的颜色，
     * 比不保护还刺眼。而暗部抑制拦不住它：它只看绝对亮度（Y<89 才削），
     * 漫画的草稿线/分格线常常是**中灰**（实测 Y 100~180 的线像素彩度 40~42，
     * 与填充区完全相同）。
     *
     * 这里造一条最朴素的对照：背景 230、竖线 140，两者都远高于暗部抑制、
     * 都低于纸白阈值 —— 也就是**两个抑制因子都管不到**的那一段。
     * 唯一能分开它们的就是局部对比度。
     */
    @Test
    fun decolorizesMidGrayLinesDarkerThanTheirNeighborhood() {
        val w = 120
        val h = 80
        val bg = 230
        val ink = 140
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                px[y * w + x] = gray(if (x % 6 == 0) ink else bg)
            }
        }
        src.setPixels(px, 0, w, 0, 0, w, h)

        val out = ColorizeBackend.composeBack(src, solid(30, 20, red), null)!!

        // 线：必须几乎无色（x=0 是边界，窗口被 clamp 削弱，从 6 开始取样）
        var worstLine = 0
        var worstAt = ""
        for (x in 6 until w step 6) {
            for (y in 0 until h step 9) {
                val c = out.getPixel(x, y)
                if (spread(c) > worstLine) {
                    worstLine = spread(c)
                    worstAt = "($x,$y) = ${Integer.toHexString(c)}"
                }
            }
        }
        assertTrue(
            "中灰线条必须被去色（最差处 $worstAt，色差 $worstLine）—— " +
                "大于 8 说明线条去色没生效，白脸上会留一圈橙色轮廓",
            worstLine <= 8
        )

        // 填充区（距线 3 px，同一个局部窗口里既有线又有填充）：颜色一点不能少
        val fill = out.getPixel(3, 40)
        assertTrue(
            "线条旁边的填充区必须保住颜色（实际 ${Integer.toHexString(fill)}，" +
                "R-B=${redBlue(fill)}）",
            redBlue(fill) > 60
        )
    }

    /**
     * 横向的线也必须抓到 —— 这条专门钉**纵向**窗口。
     *
     * 只做横向窗口（`DET_R=0` 那个退化）时，竖线能抓到、横线完全抓不到，
     * 而横线（分格线、地平线、对话框边框）在漫画里一样多。
     * 这条会红 = 纵向窗口没在工作。
     */
    @Test
    fun decolorizesHorizontalLinesToo() {
        val w = 120
        val h = 80
        val bg = 230
        val ink = 140
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val px = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // 间距 20 > 窗口高度 13，保证窗口里最多只有一条线（不然会被稀释）
                px[y * w + x] = gray(if (y % 20 == 0) ink else bg)
            }
        }
        src.setPixels(px, 0, w, 0, 0, w, h)

        val out = ColorizeBackend.composeBack(src, solid(30, 20, red), null)!!

        var worstLine = 0
        var worstAt = ""
        for (y in 20 until h step 20) {
            for (x in 0 until w step 11) {
                val c = out.getPixel(x, y)
                if (spread(c) > worstLine) {
                    worstLine = spread(c)
                    worstAt = "($x,$y) = ${Integer.toHexString(c)}"
                }
            }
        }
        assertTrue(
            "横向线条也必须被去色（最差处 $worstAt，色差 $worstLine）—— " +
                "大于 8 说明纵向窗口没在工作，只做了横向",
            worstLine <= 8
        )

        val fill = out.getPixel(60, 23)
        assertTrue(
            "横线旁边的填充区必须保住颜色（实际 ${Integer.toHexString(fill)}）",
            redBlue(fill) > 60
        )
    }

    /**
     * 反向约束：**和线条一样亮度的平涂区必须保住全额颜色**。
     *
     * 上一条如果不加这条，"亮度低于 200 就归零"也能通过 ——
     * 那样整页的中间调全被去色，上色功能等于关掉一半。
     * 这里用**和上一条的线完全相同的亮度（140）**，唯一的差别是"局部平不平"。
     */
    @Test
    fun keepsColorOnFlatAreaAtTheSameLuminanceAsTheLine() {
        val src = solid(120, 160, gray(140))
        val out = ColorizeBackend.composeBack(src, solid(60, 80, red), null)!!

        val c = out.getPixel(60, 80)
        assertTrue(
            "亮度 140 的平涂区必须拿到全额颜色（实际 ${Integer.toHexString(c)}，" +
                "R-B=${redBlue(c)}）—— 这里和上一条的线亮度完全相同，" +
                "差别只在「局部是否平坦」，所以它红说明判据退化成「亮度阈值」了",
            redBlue(c) > 150
        )
    }
}
