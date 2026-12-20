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

    private fun chromaOf(c: Int): Float {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val cb = (-0.168736f * r - 0.331264f * g + 0.5f * b) / 255f
        val cr = (0.5f * r - 0.418688f * g - 0.081312f * b) / 255f
        return kotlin.math.hypot(cb, cr)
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
        assertEquals(6, got.schemaVersion)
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

    // ------------------------------------------------------------------
    //  resolveRef：三态 + 可重试
    // ------------------------------------------------------------------

    /** 每次调用都记一笔，用来验证"到底问了几次、窗口推到哪"。 */
    private class Counter(val answer: Int?) {
        var calls = 0
        val skips = mutableListOf<Int>()
        fun provider(skip: Int): Int? { calls++; skips.add(skip); return answer }
    }

    @Test
    fun theCallThatLearnsTheRefStillReturnsIt() {
        // ★ 0.13.51 的 bug：第一次拿到基准色却 `return null`，于是**一本书的第一页
        //   永远不校准** —— 用户第一次预览看到"什么都没变"，再预览一次才有反应。
        PaletteStore.clear(ctx, key)
        val c = Counter(blue)
        assertEquals("拿到基准色的这一次就要能用", blue, PaletteStore.resolveRef(ctx, key, c::provider))
        assertEquals(1, c.calls)
        // 而且落盘了：第二次不该再问
        assertEquals(blue, PaletteStore.resolveRef(ctx, key, c::provider))
        assertEquals(1, c.calls)
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun aBookWithNoColorPageIsRetriedThenGivenUp() {
        // 取彩页要解一张图，偶发失败（坏页 / OOM）不该永久关掉整本书的功能。
        PaletteStore.clear(ctx, key)
        val c = Counter(null)
        repeat(PaletteStore.REF_MAX_TRIES) {
            assertNull(PaletteStore.resolveRef(ctx, key, c::provider))
        }
        assertEquals("试满 REF_MAX_TRIES 次", PaletteStore.REF_MAX_TRIES, c.calls)
        // 试满之后认输：再问也不去解图了（否则没有彩页的书每页都白解一次）
        assertNull(PaletteStore.resolveRef(ctx, key, c::provider))
        assertEquals("认输后不许再问 provider", PaletteStore.REF_MAX_TRIES, c.calls)
        val got = PaletteStore.load(ctx, key)
        assertNotNull(got)
        assertTrue("必须记住'已放弃'", got!!.refTried)
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun retryWindowAdvancesInsteadOfRescanningTheSamePages() {
        // ★ 2026-11-08：重试若每次都扫同样的前 8 页，结果永远相同 —— 纯浪费。
        //   窗口必须往后推：第 1 次 0..7、第 2 次 8..15、第 3 次 16..23。
        PaletteStore.clear(ctx, key)
        val c = Counter(null)
        repeat(PaletteStore.REF_MAX_TRIES) {
            assertNull(PaletteStore.resolveRef(ctx, key, c::provider))
        }
        assertEquals(
            "skip 依次是 0 / 8 / 16",
            listOf(0, PaletteStore.REF_PAGES, PaletteStore.REF_PAGES * 2),
            c.skips,
        )
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun aTransientFailureKeepsTheTryCountAndComesBackForMore() {
        PaletteStore.clear(ctx, key)
        val fail = Counter(null)
        assertNull(PaletteStore.resolveRef(ctx, key, fail::provider))
        // 第 1 次没找到：不能认输，记录还得在（refTried=false + refTries=1）
        val mid = PaletteStore.load(ctx, key)
        assertNotNull("只试过 1 次的记录不能被当成空记录丢掉", mid)
        assertEquals(1, mid!!.refTries)
        assertTrue("还有重试机会", !mid.refTried)
        // 第 2 次成功了
        val ok = Counter(blue)
        assertEquals(blue, PaletteStore.resolveRef(ctx, key, ok::provider))
        assertEquals("第二次必须真的去问", 1, ok.calls)
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun missingProviderDoesNotBurnTheBook() {
        // ★ 隐患：调用方漏传 provider 时若也落负缓存，这本书的校准就被**永久**废掉，
        //   而且没有任何报错 —— 之后补上 provider 也不会再试。
        PaletteStore.clear(ctx, key)
        assertNull(PaletteStore.resolveRef(ctx, key, null))
        assertNull("没提供者 ≠ 没有彩页：不许落盘", PaletteStore.load(ctx, key))
        // 之后补上 provider，照常工作
        val c = Counter(blue)
        assertEquals(blue, PaletteStore.resolveRef(ctx, key, c::provider))
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun refColorFromPagesSkipsPagesThatAreNotColor() {
        // 前两页是黑白页，第三页才是彩页 —— 必须继续往后找，而不是在首页就放弃。
        // 2026-12-20 起是「扫完整窗口、按分择优」：窗口里每页都会看一遍（8 页），
        // 只是同分时不换人（靠前优先），所以结果仍是第三页的蓝。
        PaletteStore.clear(ctx, key)
        val gray = solid(160, 160, 0xFF8A8A8A.toInt())
        val color = solid(160, 160, blue)
        var loaded = 0
        val ref = PaletteStore.refColorFromPages(PaletteStore.REF_PAGES) { i ->
            loaded++
            if (i < 2) gray else color
        }
        assertNotNull("第三页是彩页，应该找得到", ref)
        assertEquals("择优要扫完整窗口", PaletteStore.REF_PAGES, loaded)
        assertEquals("基准色就是第三页的蓝", 324f, hueOf(ref!!), 8f)
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun refStatsFromPagesHonorsSkip() {
        // skip=8 必须从第 8 页开始扫（load 拿到的是绝对页号），而不是又从 0 开始
        val gray = solid(160, 160, 0xFF8A8A8A.toInt())
        val color = solid(160, 160, blue)
        val loaded = mutableListOf<Int>()
        val ref = PaletteStore.refStatsFromPages(PaletteStore.REF_PAGES, skip = 8) { i ->
            loaded.add(i)
            if (i == 8) color else gray
        }
        assertNotNull("第 8 页是彩页，skip 窗口内应找到", ref)
        assertEquals(
            "skip=8 时应扫窗口 8..15（绝对页号）",
            (8 until 8 + PaletteStore.REF_PAGES).toList(),
            loaded,
        )
        PaletteStore.clear(ctx, key)
    }

    // ------------------------------------------------------------------
    //  窗口择优（2026-12-20）：多张合格彩页里挑分高的，不再「第一张就停」
    // ------------------------------------------------------------------

    /** 画一页「带人物主体」的彩页：淡暖底 + 一大块红发（与 RefPageTest.cover 同构）。 */
    private fun subjectPage(n: Int = 200): Bitmap {
        val b = solid(n, n, 0xFFF0D7BE.toInt())
        val c = Canvas(b)
        val p = Paint()
        p.isAntiAlias = false
        p.color = 0xFFDC2832.toInt()
        c.drawRect(n * 0.35f, n * 0.3f, n * 0.65f, n * 0.7f, p)
        return b
    }

    @Test
    fun refPageFromPagesPicksTheHigherScoringColorPageNotTheFirst() {
        // 第 0 页是「合格但没人物的淡彩页」（subjectScore=0 → 分 0），第 1 页是带人物主体的彩页。
        // 老行为停在首页（封面常常就是这样）；择优应该取第 1 页。
        val plain = solid(200, 200, 0xFFF0D7BE.toInt())   // 中位饱和 0.196 过闸，但无主体
        val withSubject = subjectPage()
        val picked = PaletteStore.refPageFromPages(2) { i -> if (i == 0) plain else withSubject }
        assertNotNull("窗口里有合格彩页，应选出一页", picked)
        assertTrue("应取带人物主体的第 1 页，而不是首页的淡彩页", picked === withSubject)
        val stats = PaletteStore.refStatsFromPages(2) { i -> if (i == 0) plain else withSubject }
        assertNotNull(stats)
        assertEquals(
            "基准统计必须与参考页取自同一页",
            PaletteStore.refStatsFrom(withSubject)!!.rgb,
            stats!!.rgb,
        )
    }

    @Test
    fun refPickTieKeepsTheEarlierPage() {
        // 两页同样好 → 取靠前的（同分不换人，保持「靠前优先」）
        val a = subjectPage()
        val b = subjectPage()
        val picked = PaletteStore.refPageFromPages(2) { i -> if (i == 0) a else b }
        assertTrue("同分应保留靠前的页", picked === a)
    }

    // ------------------------------------------------------------------
    //  彩度校准（2026-11-01）：鲜艳度提取 + 双统计解析 + 端到端增益
    // ------------------------------------------------------------------

    @Test
    fun refStatsCarryChromaFromTheSamePage() {
        // 彩页 → BookRef：招牌色与鲜艳度必须同页算出（各页各算会拼出错配的基准）
        val n = 200
        val b = solid(n, n, blue)
        val ref = PaletteStore.refStatsFrom(b)
        assertNotNull("这是彩页，应该取到统计", ref)
        assertEquals(blue, ref!!.rgb)
        assertNotNull("同一页应顺带算出鲜艳度", ref.chroma)
        assertTrue("blue 的鲜艳度应在 0.1~0.2：${ref.chroma}", ref.chroma!! in 0.10f..0.20f)
        // 灰度页没有统计
        assertNull(PaletteStore.refStatsFrom(solid(200, 200, 0xFF808080.toInt())))
    }

    @Test
    fun resolveBookRefPersistsChromaAndUsesCache() {
        PaletteStore.clear(ctx, key)
        var calls = 0
        val ref = PaletteStore.resolveBookRef(ctx, key) {
            calls++
            PaletteStore.BookRef(blue, 0.17f)
        }
        assertNotNull(ref)
        assertEquals(blue, ref!!.rgb)
        assertEquals(0.17f, ref.chroma!!, 1e-6f)
        // 二次解析走缓存：不再问 provider（与 refRgb 同一三态语义）
        val again = PaletteStore.resolveBookRef(ctx, key) {
            calls++
            PaletteStore.BookRef(0xFF112233.toInt(), 0.5f)
        }
        assertEquals("缓存生效，provider 只跑一次", 1, calls)
        assertEquals(blue, again!!.rgb)
        assertEquals(0.17f, again.chroma!!, 1e-6f)
        // 落盘 roundtrip：v6 必须把鲜艳度读回来
        val got = PaletteStore.load(ctx, key)
        assertEquals(0.17f, got!!.refChroma!!, 1e-6f)
        assertEquals(6, got.schemaVersion)
        PaletteStore.clear(ctx, key)
    }

    @Test
    fun calibrateChromaBoostsPalePageTowardTarget() {
        // 80% blue + 20% 白 = 淡彩页（ch≈0.125，低于作者的 0.158）
        val n = 100
        val r = (0.8f * 137 + 0.2f * 255).toInt()
        val g = (0.8f * 176 + 0.2f * 255).toInt()
        val bl = (0.8f * 228 + 0.2f * 255).toInt()
        val pale = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
        val b = solid(n, n, pale)
        // 右下角留白纸 + 黑线，验证增益不碰它们
        Canvas(b).apply {
            drawRect(n * 0.9f, 0f, n.toFloat(), n * 0.1f, Paint().apply { color = white })
            drawRect(0f, n * 0.9f, n * 0.1f, n.toFloat(), Paint().apply { color = 0xFF000000.toInt() })
        }
        val target = 0.158f   // blue 的鲜艳度（chromaTargetFrom 的量级）
        val paperBefore = b.getPixel(n - 5, 5)
        val lineBefore = b.getPixel(5, n - 5)
        val hueBefore = hueOf(b.getPixel(50, 50))

        val st = PaletteStore.calibrateChroma(ctx, b, target)
        assertNotNull(st)
        assertTrue("缺口 ~21% 应该增益：${st!!.why}", st.ok)
        assertTrue("增益应 ~1.26：${st.gain}", st.gain in 1.20f..1.30f)

        val after = b.getPixel(50, 50)
        assertTrue("彩度应提上来：${chromaOf(after)}", chromaOf(after) > 0.14f)
        assertEquals("色相必须一动不动", hueBefore, hueOf(after), 2f)
        assertEquals("白纸一个像素都不许动", paperBefore, b.getPixel(n - 5, 5))
        assertEquals("黑线一个像素都不许动", lineBefore, b.getPixel(5, n - 5))
    }

    @Test
    fun calibrateChromaSkipsWhenAlreadyVivid() {
        val b = solid(100, 100, blue)   // ch≈0.158，目标同量级 → 增益 <1.05
        val st = PaletteStore.calibrateChroma(ctx, b, 0.160f)
        assertNotNull(st)
        assertTrue("只差 1% 必须跳过：${st!!.why}", !st.ok)
    }

    // ------------------------------------------------------------------
    //  准则一（2026-11-08）：参考色取自书内彩页的**人物主体**，不是整页平均
    // ------------------------------------------------------------------

    @Test
    fun refColorComesFromSubjectNotWholePage() {
        // 淡彩背景 + 大片红发（人物主体）+ 左上角高饱和蓝标题字。
        // 整页统计会把红发与标题中和成说不清的紫调；准则一要求只在主体内统计。
        val n = 200
        val b = solid(n, n, 0xFFF0D7BE.toInt())   // 淡暖背景，s=0.196
        val c = Canvas(b)
        val p = Paint()
        p.isAntiAlias = false
        p.color = 0xFFDC2832.toInt()              // 红发 (220,40,50)
        c.drawRect(70f, 60f, 130f, 140f, p)
        p.color = 0xFF1E46E6.toInt()              // 蓝标题 (30,70,230)
        c.drawRect(5f, 5f, 45f, 45f, p)

        val ref = PaletteStore.refStatsFrom(b)
        assertNotNull("这是书内真彩页，应取到基准", ref)
        val rgb = ref!!.rgb ?: error("彩页必须有招牌色")
        val r = (rgb shr 16) and 0xFF
        val bl = rgb and 0xFF
        assertTrue(
            "基准色必须是人物主体的红，不能被标题蓝带偏：r=$r b=$bl",
            r > 190 && r - bl > 140,
        )
        assertNotNull("同一张彩页应顺带算出鲜艳度", ref.chroma)
    }

    @Test
    fun redInkCopyrightPageCannotBecomeTheBookRef() {
        // 白纸 + 一小块鲜红印章：整体中位饱和为 0，必须判定「不是彩页」。
        val n = 200
        val b = solid(n, n, white)
        val c = Canvas(b)
        val p = Paint()
        p.isAntiAlias = false
        p.color = 0xFFD01020.toInt()
        c.drawRect(10f, 10f, 60f, 60f, p)
        assertNull("版权页不能当全书基准", PaletteStore.refStatsFrom(b))
    }
}
