package com.dsh.comic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * `ColorizeBackend` 里**不依赖 ORT native** 的那部分：内容区探测、贴回原位、
 * 彩度缩略图的所有权、以及 `available()` 的廉价性。
 *
 * ★ 为什么这些必须单测：
 *   上色链路真正"不能用"的形态有三种，都**不**表现为崩溃，只表现为"结果不对"：
 *    1. **内容错位** —— 裁白边上色后整张拉伸回原尺寸，线条与色块对不上。
 *       2026-10-18 那次"端到端跑通"只比了推理小图的彩度（设备 2.51 == Python 2.51），
 *       小图之后还有一步"拉回原页"，那一步没人看过。这个用例就是守住它。
 *    2. **白边被填** —— 贴回时没铺白底，被裁掉的白边位置露出拉伸的内容 / 透明黑。
 *    3. **回收了调用方的位图** —— `progressiveThumb` / `createScaledBitmap` 在尺寸
 *       恰好相等时会**返回入参本身**，顺手 recycle 就把 `PageLoader` 缓存里的图毁了，
 *       表现为"翻到某页之后整本都白屏"。这类 bug 只在特定尺寸触发，肉眼复现极难。
 *
 * 真正的推理（ORT 建会话 + 跑图）在 JVM 上跑不了 —— native 库是 Android ABI 的，
 * 那部分只能真机验证；这里只钉住"纯几何 + 所有权"这半边。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
// ★ 必须 NATIVE：默认的 LEGACY 图形模式里 Bitmap/Canvas 是空实现 ——
//   drawColor 不落像素、getPixel 恒返回 0，像素断言全部失效（会假绿或假红）。
//   这一组用例的**全部价值**就在像素上（内容有没有错位、白边是不是白的）。
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ColorizeGeometryTest {

    private val white = 0xFFFFFFFF.toInt()
    private val red = 0xFFFF0000.toInt()
    private val blue = 0xFF0000FF.toInt()
    private val gray = 0xFF808080.toInt()

    private fun ctx(): Context = ApplicationProvider.getApplicationContext()

    /** 造一张白底页，在 [content] 区域涂灰（= 有内容）。 */
    private fun pageWithContent(w: Int, h: Int, content: Rect): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(white)
        c.drawRect(
            content.left.toFloat(), content.top.toFloat(),
            content.right.toFloat(), content.bottom.toFloat(),
            Paint().apply { color = gray }
        )
        return b
    }

    // ------------------------------------------------------------------
    //  findContentRect
    // ------------------------------------------------------------------

    @Test
    fun findsContentRectInsideWhiteBorders() {
        val content = Rect(20, 50, 180, 250)
        val src = pageWithContent(200, 300, content)
        val r = ColorizeBackend.findContentRect(src)
        assertNotNull("四周有白边时必须识别出内容区", r)
        // 2% 安全边会让结果比内容略大，但不该缩进内容里，也不该贴着整页边
        assertTrue("左边不该切进内容", r!!.left <= content.left)
        assertTrue("上边不该切进内容", r.top <= content.top)
        assertTrue("右边不该切进内容", r.right >= content.right)
        assertTrue("下边不该切进内容", r.bottom >= content.bottom)
        assertTrue("不该把白边整块留下来", r.left > 0 && r.top > 0)
        assertTrue("不该把白边整块留下来", r.right < 200 && r.bottom < 300)
    }

    @Test
    fun fullBleedPageNeedsNoTrim() {
        // 满幅内容（没有白边）：返回 null = 整页都算内容，省掉一次裁剪与一次画布
        val src = pageWithContent(200, 300, Rect(0, 0, 200, 300))
        assertNull("满幅页不该被裁", ColorizeBackend.findContentRect(src))
    }

    @Test
    fun blankPageHasNoContentRect() {
        val src = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        Canvas(src).drawColor(white)
        assertNull("全白页没有内容区", ColorizeBackend.findContentRect(src))
    }

    @Test
    fun tinyBitmapIsNotTrimmed() {
        val src = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        assertNull("过小的位图不裁（也没意义）", ColorizeBackend.findContentRect(src))
    }

    /**
     * ★ 回归：宽度恰好等于缩略图宽（128）时，`createScaledBitmap` 会**返回入参本身**。
     * 旧实现无条件 `small.recycle()`，于是把调用方还要用的 `src` 毁了。
     * 后续 `toGray(src)` 对已回收位图操作 → 这一页永远上色失败，且只在 128 宽的页上出现。
     */
    @Test
    fun doesNotRecycleCallerBitmapWhenThumbSizeMatches() {
        val src = pageWithContent(128, 200, Rect(10, 20, 118, 180))
        ColorizeBackend.findContentRect(src)
        assertFalse("findContentRect 不该回收调用方的位图", src.isRecycled)
    }

    /**
     * ★ 回归：页宽 ≤ 64 时 `progressiveThumb` 直接返回 `src`，`chromaOf` 旧实现会 recycle 它。
     * `chromaOf` 是 `enhance` 的第一句 —— 一旦回收，后面全部对已回收位图操作。
     */
    @Test
    fun chromaOfDoesNotRecycleCallerBitmap() {
        val src = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        Canvas(src).drawColor(gray)
        ColorizeBackend.chromaOf(src)
        assertFalse("chromaOf 不该回收调用方的位图", src.isRecycled)
    }

    // ------------------------------------------------------------------
    //  composeBack：贴回原位
    // ------------------------------------------------------------------

    /**
     * ★ 这条是整个文件里最重要的一条。
     *
     * 场景：200×300 的页，内容区在 (20,50)-(180,250)，上色结果（colored）是**全红**。
     *
     *  - 正确行为：红色只出现在内容区，四周白边保持白。
     *  - 旧行为（裁白边 → 上色 → 整张拉伸回 200×300）：红色铺满整页，
     *    **(5,5) 也会是红的** —— 白边被拉伸的内容填掉了，而且内容被拉伸变形。
     *
     * 所以断言"角落必须是白的"就能钉死这个错位。
     *
     * ★ 2026-11-01：贴回改成 [ColorizeBackend.composeKeepLuma]（保亮度）后，
     *   内容区中心不再是**纯**红 —— 红色只提供色度，亮度取原图那个灰 (0x80)。
     *   所以中心是"亮红"≈(255,52,52) 而不是 (255,0,0)。断言改成"红得明确"，
     *   而不是钉死某个 RGB 值：这里要守的是**位置**，颜色精确值由
     *   `ColorizeComposeTest` 那组用例守。
     */
    @Test
    fun composeBackPutsColorInsideContentRectOnly() {
        val content = Rect(20, 50, 180, 250)
        val src = pageWithContent(200, 300, content)
        val trim = ColorizeBackend.findContentRect(src)!!
        val colored = Bitmap.createBitmap(160, 200, Bitmap.Config.ARGB_8888)
        Canvas(colored).drawColor(red)

        val out = ColorizeBackend.composeBack(src, colored, trim)!!

        assertEquals("输出必须还是原页尺寸", 200, out.width)
        assertEquals(300, out.height)
        val center = out.getPixel(100, 150)
        val cr = (center shr 16) and 0xFF
        val cg = (center shr 8) and 0xFF
        val cb = center and 0xFF
        assertTrue("内容区中心该是上色结果（红），实际 R=$cr G=$cg B=$cb", cr > 240)
        assertTrue("内容区中心该是上色结果（红），实际 R=$cr G=$cg B=$cb", cg < 90 && cb < 90)
        assertEquals("左上白边必须还是白的（错位的判据）", white, out.getPixel(5, 5))
        assertEquals("左下白边必须还是白的", white, out.getPixel(5, 295))
        assertEquals("右上白边必须还是白的", white, out.getPixel(195, 5))
        assertTrue("colored 应被回收（所有权归本方法）", colored.isRecycled)
    }

    /**
     * ★ 回归：贴回时若漏了铺白底，`createBitmap` 的初始像素是全透明黑，
     * 存成 PNG 后阅读端会看到黑边（夜间模式下尤其刺眼）。
     */
    @Test
    fun composeBackFillsTrimmedBordersWithWhiteNotTransparent() {
        val src = pageWithContent(200, 300, Rect(20, 50, 180, 250))
        val trim = ColorizeBackend.findContentRect(src)!!
        val colored = Bitmap.createBitmap(160, 200, Bitmap.Config.ARGB_8888)
        Canvas(colored).drawColor(red)

        val out = ColorizeBackend.composeBack(src, colored, trim)!!
        val corner = out.getPixel(2, 2)
        assertEquals("白边的 alpha 必须是不透明", 0xFF, (corner ushr 24) and 0xFF)
        assertEquals("白边必须填白，不能是透明/黑", white, corner)
    }

    @Test
    fun composeBackWithoutTrimScalesToWholePage() {
        // 灰底整页（不裁）：上色结果是蓝的，那么整页都该偏蓝
        val src = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        Canvas(src).drawColor(gray)
        val colored = Bitmap.createBitmap(100, 150, Bitmap.Config.ARGB_8888)
        Canvas(colored).drawColor(blue)

        val out = ColorizeBackend.composeBack(src, colored, null)!!
        assertEquals(200, out.width)
        assertEquals(300, out.height)
        val corner = out.getPixel(1, 1)
        val r = (corner shr 16) and 0xFF
        val g = (corner shr 8) and 0xFF
        val b = corner and 0xFF
        assertTrue("整页都是内容时角落也该是上色结果（蓝），实际 R=$r G=$g B=$b",
            b > 200 && b - r > 60 && b - g > 60)
    }

    /**
     * ★ 2026-11-01：贴回改成保亮度后，`composeBack` **不再**有"尺寸已相同就原样返回"
     * 这条捷径 —— 它必须逐像素重组（亮度取原图），所以永远返回新位图。
     * 这条用例守的是所有权：`colored` 被接管并回收，返回的**不是**同一张。
     */
    @Test
    fun composeBackAlwaysReturnsFreshBitmapAndRecyclesColored() {
        val src = Bitmap.createBitmap(100, 150, Bitmap.Config.ARGB_8888)
        Canvas(src).drawColor(gray)
        val colored = Bitmap.createBitmap(100, 150, Bitmap.Config.ARGB_8888)
        Canvas(colored).drawColor(red)
        val out = ColorizeBackend.composeBack(src, colored, null)!!
        assertTrue("不能把 colored 自己当结果返回（它会被回收）", out !== colored)
        assertTrue("colored 必须被回收", colored.isRecycled)
        assertEquals(100, out.width)
        assertEquals(150, out.height)
    }

    // ------------------------------------------------------------------
    //  available：必须廉价
    // ------------------------------------------------------------------

    /**
     * ★ 回归：`available()` 会在 **UI 线程**被调用（`EnhanceBackends.current()` 对每个
     * 注册后端都问一遍，设置页与翻页路径都在主线程调它）。
     *
     * 旧实现是 `session(ctx) != null` —— 首次会**在主线程拷贝 61 MB 模型 + 建 ORT 会话**，
     * 点开设置页直接卡住，属 ANR 级缺陷。这里断言"调用它不会在 filesDir 里生成模型副本"。
     */
    @Test
    fun availableDoesNotCopyModelToDisk() {
        val c = ctx()
        val dest = File(c.filesDir, "manga-colorize-fp16.onnx")
        dest.delete()
        ColorizeBackend.available(c)
        assertFalse(
            "available() 不能顺手把 61 MB 模型拷出来 —— 那是在 UI 线程上干重活",
            dest.exists()
        )
    }

    @Test
    fun availableIsStableAcrossCalls() {
        // 不锁死"有没有模型"（取决于打包方式），只要求它不抛、且同一状态下结论稳定
        val c = ctx()
        assertEquals(
            "同一状态下两次调用必须一致",
            ColorizeBackend.available(c),
            ColorizeBackend.available(c)
        )
    }
}
