package com.dsh.comic.color

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [PaletteStore] 的彩页参考色：持久化三态 + 端到端校准。
 *
 * ## 为什么三态必须测
 * `refRgb == null` 有两种意思 ——「还没找」和「找过了，这本书没有彩页」。
 * 分不开的后果：没有彩页的书**每一页**都会去解一次首页（几十毫秒 × 全本页数），
 * 日志刷满，而且看起来像"功能时好时坏"。
 *
 * ## 为什么端到端要测
 * [HueRefTest] 只测算法；这里测的是「取像素 → 统计 → 判定 → 逐行写回」这条链
 * 在真 Bitmap 上走通，而且**皮肤和纸一个像素都没变**（算法对但接线错是常见坑：
 * 比如逐行 setPixels 的 offset 写错，整页会错行）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PaletteStoreRefTest {

    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val key = "test-ref-book"

    private val blue = 0xFF89B0E4.toInt()
    private val hairWarm = 0xFFE8B084.toInt()
    private val skin = 0xFFE3C8B4.toInt()
    private val white = 0xFFFFFFFF.toInt()

    private fun solid(w: Int, h: Int, color: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(b).drawColor(color)
        return b
    }

    private fun hueOf(c: Int): Float {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val cb = (-0.168736f * r - 0.331264f * g + 0.5f * b) / 255f
        val cr = (0.5f * r - 0.418688f * g - 0.081312f * b) / 255f
        return HueRef.degOf(cb, cr)
    }

    @Test
    fun refColorComesFromTheColorPage() {
        // 造一张彩页：60% 浅蓝 + 20% 皮肤 + 20% 白
        val n = 200
        val b = solid(n, n, blue)
        val c = Canvas(b)
        val p = Paint()
        p.color = skin
        c.drawRect(0f, 0f, n.toFloat(), n * 0.2f, p)
        p.color = white
        c.drawRect(0f, n * 0.8f, n.toFloat(), n.toFloat(), p)

        val ref = PaletteStore.refColorFrom(b)
        assertNotNull("这是彩页，应该能取到基准色", ref)
        assertEquals(324f, hueOf(ref!!), 8f)
    }

    @Test
    fun grayPageHasNoRefColor() {
        val b = solid(200, 200, 0xFF808080.toInt())
        assertNull("灰度页不能当基准", PaletteStore.refColorFrom(b))
    }

    @Test
    fun refSurvivesSaveAndLoad() {
        PaletteStore.clear(ctx, key)
        PaletteStore.save(
            ctx, key,
            PaletteStore.BookPalette(key, emptyList(), 0, 12345L, refRgb = blue, refTried = true)
        )
        val got = PaletteStore.load(ctx, key)
        assertNotNull(got)
        assertEquals(blue, got!!.refRgb)
        assertTrue(got.refTried)
        assertEquals(2, got.schemaVersion)
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun noColorPageIsRememberedNotRetried() {
        // ★ 三态的关键：refRgb=null 但 refTried=true 必须**读得回来**。
        //   读成 null 的话，没有彩页的书每页都会重解首页。
        PaletteStore.clear(ctx, key)
        PaletteStore.save(
            ctx, key,
            PaletteStore.BookPalette(key, emptyList(), 0, 1L, refRgb = null, refTried = true)
        )
        val got = PaletteStore.load(ctx, key)
        assertNotNull("找过了但没有彩页 —— 这条记录必须还在", got)
        assertNull(got!!.refRgb)
        assertTrue(got.refTried)
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun calibrateTurnsHairBlueAndLeavesSkinAndPaperAlone() {
        PaletteStore.clear(ctx, key)
        // 200×200：4% 暖发色块（40×40）+ 4% 皮肤块 + 其余白纸
        val n = 200
        val b = solid(n, n, white)
        val c = Canvas(b)
        val p = Paint()
        p.isAntiAlias = false
        p.color = hairWarm
        c.drawRect(0f, 0f, 40f, 40f, p)
        p.color = skin
        c.drawRect(100f, 100f, 140f, 140f, p)

        val hairBefore = b.getPixel(20, 20)
        val skinBefore = b.getPixel(120, 120)
        val paperBefore = b.getPixel(180, 20)
        assertEquals(hairWarm, hairBefore)

        val st = PaletteStore.calibrate(ctx, b, blue)
        assertNotNull("统计应该成功", st)
        assertTrue("4% 高彩、色差 ~171° → 应该涂：${st!!.why}", st.ok)

        val hairAfter = b.getPixel(20, 20)
        assertEquals("发色必须变成彩页的蓝", 324f, hueOf(hairAfter), 10f)
        assertEquals("皮肤一个像素都不许动", skinBefore, b.getPixel(120, 120))
        assertEquals("白纸一个像素都不许动", paperBefore, b.getPixel(180, 20))
        // 逐行写回没写错行的佐证：发块中心变了、皮肤块中心没变（上面两条已覆盖），
        // 再确认发块之外的一圈也是原色
        assertEquals(white, b.getPixel(60, 20))
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun calibrateRejectsPageWideTint() {
        // 40% 高彩 = 整页色调，必须一个像素都不动
        val n = 200
        val b = solid(n, n, hairWarm)
        val c = Canvas(b)
        val p = Paint()
        p.color = white
        c.drawRect(0f, 0f, n.toFloat(), n * 0.6f, p)
        val before = b.getPixel(20, 150)

        val st = PaletteStore.calibrate(ctx, b, blue)
        assertNotNull(st)
        assertTrue("整页色调必须挡住", !st!!.ok)
        assertEquals("没通过判定就不许改像素", before, b.getPixel(20, 150))
        PaletteStore.clear(ctx, key)
    }
}
