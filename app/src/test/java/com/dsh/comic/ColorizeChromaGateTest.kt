package com.dsh.comic

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 彩度闸（`ColorizeBackend.chromaOf` / `gateOf`）的判据不变量。
 *
 * ## 为什么这个闸值得单测
 *
 * 它错的两个方向代价**极不对称**，而且都**不崩溃**，只表现为"结果不对"：
 *  - 把彩页当黑白页 → 送去 AI 上色，用户的彩漫被模型重画一遍颜色（不可逆地难看）；
 *  - 把黑白页当彩页 → 少上一页，页面还是原样（用户多半以为是"这页没什么可上的"）。
 *
 * 2026-11-01 之前这道闸用的**灰世界归一** + 阈值 30，实际上几乎没在工作：
 * 15 张样本里 6 张彩页有 4 张被送去上色。换白点归一后黑白页量到 0.55~1.72、
 * 粉彩页 12.08，才有了能用的判据。这些用例就是钉住新刻度的**两端**。
 *
 * ## 为什么必须 NATIVE 图形模式
 *
 * 判据全在像素上。LEGACY 模式下 Bitmap/Canvas 是空实现（drawColor 不落像素、
 * getPixel 恒返回 0），所有断言都会变成假绿。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ColorizeChromaGateTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    /**
     * 造一页"黑白漫画"：白纸 + 若干黑色块 + 灰阶条。
     *
     * 刻意**三通道完全相等** —— 这样"彩度"的唯一来源只可能是归一化本身，
     * 归一化一旦写错（比如把白参考算偏）就会立刻被测出来。
     */
    private fun grayPage(w: Int = 200, h: Int = 300): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(white)
        val p = Paint()
        // 黑框 + 黑块（模拟分格线和人物剪影）
        p.color = black
        c.drawRect(10f, 10f, w - 10f, 14f, p)
        c.drawRect(10f, h - 14f, w - 10f, h - 10f, p)
        c.drawRect(20f, 40f, 90f, 160f, p)
        // 灰阶条：0~255 每 16 一档，覆盖所有亮度
        for (i in 0 until 16) {
            val v = i * 17
            p.color = Color.rgb(v, v, v)
            c.drawRect(20f + i * 10f, 200f, 28f + i * 10f, 260f, p)
        }
        return bmp
    }

    /** 给整页叠一层夜间暖色滤镜：白底变成 (255,246,215)，与阅读端实测值一致。 */
    private fun withNightFilter(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val c = px[i]
            val r = (c shr 16) and 0xFF
            val g = ((c shr 8) and 0xFF) * 246 / 255
            val b = (c and 0xFF) * 215 / 255
            px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    /** 在灰度页上盖一块纯色矩形（占整页面积约 [frac]）。 */
    private fun grayPageWithPatch(frac: Double, color: Int): Bitmap {
        val bmp = grayPage()
        val area = bmp.width.toDouble() * bmp.height * frac
        // 做成接近正方形
        val side = Math.sqrt(area).toInt()
        val c = Canvas(bmp)
        val p = Paint()
        p.color = color
        c.drawRect(100f, 170f, 100f + side, 170f + side, p)
        return bmp
    }

    // ───────────────────────── 判据：两端 ─────────────────────────

    /**
     * 黑白页必须判成 MONO。
     *
     * 这是"功能还在"的最低要求：判成 COLORED 的话，离线预增强一页都不会跑，
     * 表现是"开了 AI 上色但什么都没发生"。
     */
    @Test
    fun grayPageIsMono() {
        val ch = ColorizeBackend.chromaOf(grayPage())
        assertTrue("纯灰页的彩度应该接近 0，实际 $ch", ch < 1f)
        assertEquals(ColorizeBackend.ColorGate.MONO, ColorizeBackend.gateOf(ch))
    }

    /**
     * ★ 这条是归一化存在的**全部理由**。
     *
     * 阅读端会给位图叠一层夜间暖色滤镜（白底 (255,246,215)）。不归一的话，
     * 同一张黑白页会量出 25~31 的彩度 —— 早先的实测数字，于是每一页都被当成
     * 彩页跳过，AI 上色"完全没生效"。
     *
     * 灰世界归一能消掉这层色偏，但代价是"页面上有真彩色时给白纸补上互补色"
     * （见 chromaOf 的注释）。白点归一应该两边都对：滤镜消掉、真彩色保留。
     */
    @Test
    fun nightFilterDoesNotTurnGrayPageColored() {
        val plain = grayPage()
        val warm = withNightFilter(plain)
        val chWarm = ColorizeBackend.chromaOf(warm)
        assertTrue("叠了暖色滤镜的黑白页仍是黑白页，彩度 $chWarm 不该超过 3", chWarm < 3f)
        assertEquals(ColorizeBackend.ColorGate.MONO, ColorizeBackend.gateOf(chWarm))
        // 归一化之后的彩度应该和"没滤镜"时几乎一样（滤镜是可逆的整体色偏）
        val chPlain = ColorizeBackend.chromaOf(plain)
        assertTrue(
            "滤镜不该改变判据（无滤镜 $chPlain，有滤镜 $chWarm）",
            Math.abs(chWarm - chPlain) < 1.5f
        )
    }

    /**
     * 粉彩/低饱和彩页必须**不能**落进 MONO。
     *
     * 这正是旧判据失败的地方：`pastel_room` 用灰世界归一量到 4.10，与黑白页
     * 噪声带重叠；白点归一后是 12.08。这里用"整页淡色"复现该场景 ——
     * 每块都是极低饱和度（差 20/255），但整页确实有颜色。
     */
    @Test
    fun paleColoredPageIsNotMono() {
        val bmp = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint()
        // 淡粉 / 淡黄 / 淡蓝 / 淡绿，各自只比白色暗一点、偏一点
        val pale = intArrayOf(
            Color.rgb(250, 235, 232),
            Color.rgb(252, 246, 226),
            Color.rgb(232, 238, 250),
            Color.rgb(234, 248, 236),
        )
        for (row in 0 until 2) for (col in 0 until 2) {
            p.color = pale[row * 2 + col]
            c.drawRect(
                (col * 100).toFloat(), (row * 150).toFloat(),
                (col * 100 + 100).toFloat(), (row * 150 + 150).toFloat(), p
            )
        }
        val ch = ColorizeBackend.chromaOf(bmp)
        assertTrue(
            "整页淡彩必须被判出来（彩度 $ch），否则会被送去重画",
            ColorizeBackend.gateOf(ch) != ColorizeBackend.ColorGate.MONO
        )
    }

    /** 高饱和彩页必须判成 COLORED（直接跳过）。 */
    @Test
    fun saturatedColoredPageIsColored() {
        val bmp = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint()
        val vivid = intArrayOf(
            Color.rgb(220, 40, 40), Color.rgb(40, 180, 60),
            Color.rgb(40, 70, 220), Color.rgb(240, 200, 30),
        )
        for (row in 0 until 2) for (col in 0 until 2) {
            p.color = vivid[row * 2 + col]
            c.drawRect(
                (col * 100).toFloat(), (row * 150).toFloat(),
                (col * 100 + 100).toFloat(), (row * 150 + 150).toFloat(), p
            )
        }
        val ch = ColorizeBackend.chromaOf(bmp)
        assertEquals(
            "高饱和彩页必须判成 COLORED（彩度 $ch）",
            ColorizeBackend.ColorGate.COLORED, ColorizeBackend.gateOf(ch)
        )
    }

    /**
     * 整页饱和黄、**没有白纸**的页不能因为"白参考的 B≈0"就算成彩度 0。
     *
     * 踩过的坑：归一化原来写的是"任一通道参考值 ≤1 就放弃归一"，于是
     * 最亮 3% 是纯黄（B=0）的页会走这条分支返回 0 —— 一页**最该跳过**的彩页
     * 反而被判成黑白页送去重画。现在改成夹住缩放系数。
     */
    @Test
    fun pageWithoutWhitePointStillCountsAsColored() {
        val bmp = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint()
        p.color = Color.rgb(250, 220, 20)
        c.drawRect(0f, 0f, 200f, 300f, p)          // 整页黄，没有任何白
        p.color = Color.rgb(180, 30, 30)
        c.drawRect(20f, 20f, 120f, 140f, p)        // 一块红，制造第二个色相
        val ch = ColorizeBackend.chromaOf(bmp)
        assertEquals(
            "没有白纸的彩页也必须判成 COLORED（彩度 $ch）",
            ColorizeBackend.ColorGate.COLORED, ColorizeBackend.gateOf(ch)
        )
    }

    /**
     * 黑白页 + 一小块彩色（`hr_06` 那种"黑白页里夹着几句红/绿小字"）落在**模糊区**。
     *
     * 这条**不是**要求判对 —— 单页统计量在这里本来就分不开（一页 97% 黑白 + 3% 彩字，
     * 和一页整页极淡粉彩，平均彩度就是会重合）。要求的是"别硬判成黑白页"：
     * 批量路径会跳过它（保守），用户主动预览时才上色并提示。
     */
    @Test
    fun smallColoredPatchLandsInUnsureBand() {
        val bmp = grayPageWithPatch(0.025, Color.rgb(220, 30, 30))
        val ch = ColorizeBackend.chromaOf(bmp)
        assertEquals(
            "黑白页上 2.5% 面积的彩色应该落进模糊区（彩度 $ch）",
            ColorizeBackend.ColorGate.UNSURE, ColorizeBackend.gateOf(ch)
        )
    }

    /** 全黑页没有可判断的信息，不能算出离谱的彩度（会被 MIN_CONTENT_STD 单独挡掉）。 */
    @Test
    fun blackPageHasNoChroma() {
        val bmp = Bitmap.createBitmap(120, 180, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(black)
        assertEquals(0f, ColorizeBackend.chromaOf(bmp), 0.001f)
    }

    // ───────────────────────── 判据：边界 ─────────────────────────

    /** 三态闸的边界语义（纯函数，逐个钉）。 */
    @Test
    fun gateBoundaries() {
        val g = ColorizeBackend::gateOf
        assertEquals(ColorizeBackend.ColorGate.MONO, g(0f))
        assertEquals(ColorizeBackend.ColorGate.MONO, g(2.99f))
        assertEquals(ColorizeBackend.ColorGate.UNSURE, g(3f))
        assertEquals(ColorizeBackend.ColorGate.UNSURE, g(9.99f))
        assertEquals(ColorizeBackend.ColorGate.COLORED, g(10f))
        assertEquals(ColorizeBackend.ColorGate.COLORED, g(255f))
    }

    // ───────────────────────── 判据：真实漫画页 ─────────────────────────

    /**
     * 真实页回归。合成图**测不出**归一化方式的好坏（见下），必须用真页。
     *
     * 四张夹具（`src/test/resources/chroma/`，各缩到 420 宽，合计 ~290 KB）：
     *
     * | 文件 | 来自 | 是什么 |
     * |---|---|---|
     * | `bw_real.jpg` | `real_samples/hr_05` | 真黑白扫描页 |
     * | `bw_letters.jpg` | `real_samples/hr_06` | 黑白页 + 少量彩色小字（**模糊区**） |
     * | `pale.jpg` | ComfyUI `pastel_room` | 整页粉彩（低饱和彩页） |
     * | `vivid.jpg` | ComfyUI `col_park` | 普通彩页 |
     *
     * ★ 为什么非要有这一条：把归一化从白点换回**灰世界**，上面所有合成图用例
     *   **全部照旧通过**（合成页太干净，两种归一化给出相似结果）。而真页上
     *   `pale` 会从 11.63 掉到 4.10 —— 落进模糊区。再淡一点的粉彩页就会掉到
     *   3 以下被判成黑白页送去重画，正是这次要修的那个 bug。
     *   这条用例就是**唯一**能抓住"归一化被改回去"的哨兵。
     */
    @Test
    fun realPagesLandInExpectedBands() {
        // 名字 → (无滤镜时应有的判定, 夜间滤镜下应有的判定)
        val cases = listOf(
            Triple("bw_real", ColorizeBackend.ColorGate.MONO, ColorizeBackend.ColorGate.MONO),
            // 黑白页夹着几句红/绿小字：单页统计量分不开，只能进模糊区
            Triple("bw_letters", ColorizeBackend.ColorGate.UNSURE, ColorizeBackend.ColorGate.UNSURE),
            // ★ 灰世界归一在这里会给 4.10（UNSURE）；白点归一给 11.6（COLORED）
            Triple("pale", ColorizeBackend.ColorGate.COLORED, ColorizeBackend.ColorGate.COLORED),
            Triple("vivid", ColorizeBackend.ColorGate.COLORED, ColorizeBackend.ColorGate.COLORED),
        )
        for ((name, plainGate, nightGate) in cases) {
            val plain = loadFixture(name)
            val chPlain = ColorizeBackend.chromaOf(plain)
            assertEquals("$name 无滤镜：彩度 $chPlain", plainGate, ColorizeBackend.gateOf(chPlain))

            val warm = withNightFilter(plain)
            val chWarm = ColorizeBackend.chromaOf(warm)
            assertEquals("$name 夜间滤镜：彩度 $chWarm", nightGate, ColorizeBackend.gateOf(chWarm))
        }
    }

    private fun loadFixture(name: String): Bitmap {
        val stream = javaClass.classLoader!!.getResourceAsStream("chroma/$name.jpg")
            ?: throw AssertionError("测试资源缺失：chroma/$name.jpg")
        val bmp = stream.use { android.graphics.BitmapFactory.decodeStream(it) }
        assertTrue("$name 解码失败（Robolectric 图形模式不对？）", bmp != null)
        return bmp!!
    }
}
