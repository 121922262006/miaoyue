package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 解码尺寸策略（大图内存压测后的修复）。
 *
 * 实测数据（模拟器 512 MB 堆）驱动的边界：
 * - 8000×12000 的扫描页在「原图」档会解成 384 MB → 真机必被杀；
 * - 普通页（≤2× 屏幕）应当**完全不受影响**（sampleSize 与修复前一致）。
 */
class DecodeSizingTest {

    // 1280×720 屏幕，档位倍率 1/3/100
    private val screenW = 1280
    private val screenH = 720

    @Test
    fun normalPageIsUnaffected() {
        // 1600×2400 的常见漫画页，默认档（2× 屏幕 = 2560×1440）：
        // 减半后 800 < 2560 不满足 → sampleSize 保持 1（与修复前一致）
        assertEquals(1, DecodeSizing.sampleSize(1600, 2400, 2560, 1440, byteCap = 24 shl 20))
        // 稍大一点需要减半
        assertEquals(2, DecodeSizing.sampleSize(6000, 9000, 2560, 1440, byteCap = 64 shl 20))
    }

    @Test
    fun hugePageAtOriginalResolutionIsCapped() {
        // 这就是压测里 native heap 冲到 414 MB 的那张图：
        // 原图档（100× 屏幕预算）本来会 sampleSize=1 → 384 MB；
        // 24 MB 预算下必须降到 2000×3000（s=4，24 MB）
        val cap = 24 shl 20
        val s = DecodeSizing.sampleSize(8000, 12000, screenW * 100, screenH * 100, cap)
        assertEquals(4, s)
        assertTrue(DecodeSizing.decodedBytes(8000, 12000, s) <= cap)
        assertTrue("守卫应当被触发", DecodeSizing.guarded(8000, 12000, screenW * 100, screenH * 100, cap))
    }

    @Test
    fun hugePageAtHighQualityIsAlsoCapped() {
        // 高清档（3× 屏幕 = 3840×2160）：原来 sampleSize=2 → 4000×6000 = 96 MB（实测 140 MB native）
        val cap = 24 shl 20
        val s = DecodeSizing.sampleSize(8000, 12000, screenW * 3, screenH * 3, cap)
        assertTrue("至少要降到 4 以上", s >= 4)
        assertTrue(DecodeSizing.decodedBytes(8000, 12000, s) <= cap)
    }

    @Test
    fun capIsRespectedForEveryResolutionTier() {
        // 不管用户选哪档、图多大，解出来的字节数都不能超过预算
        val cap = 32 shl 20
        val sizes = listOf(2000 to 3000, 4000 to 6000, 8000 to 12000, 12000 to 4000, 20000 to 30000)
        val scales = listOf(1, 2, 3, 100)
        for ((w, h) in sizes) {
            for (sc in scales) {
                val s = DecodeSizing.sampleSize(w, h, screenW * sc, screenH * sc, cap)
                val bytes = DecodeSizing.decodedBytes(w, h, s)
                assertTrue("${w}x$h @${sc}× 解出 $bytes 字节，超预算", bytes <= cap)
                assertTrue("sampleSize 必须是 2 的幂", s > 0 && (s and (s - 1)) == 0)
            }
        }
    }

    @Test
    fun budgetScalesWithHeapAndIsClamped() {
        assertEquals("小内存机给 24 MB", 24 shl 20, DecodeSizing.budget(192L shl 20))
        assertEquals("大内存机给 64 MB", 64 shl 20, DecodeSizing.budget(512L shl 20))
        assertEquals("再大也不超过 64 MB", 64 shl 20, DecodeSizing.budget(4096L shl 20))
        assertEquals("极小堆也不低于 16 MB", 16 shl 20, DecodeSizing.budget(64L shl 20))
    }

    @Test
    fun degenerateInputsAreSafe() {
        assertEquals("宽高非法时不动", 1, DecodeSizing.sampleSize(0, 0, 100, 100, 1 shl 20))
        assertFalse(DecodeSizing.guarded(0, 0, 100, 100, 1 shl 20))
        assertEquals(0L, DecodeSizing.decodedBytes(0, 0, 1))
        // sampleSize 传 0 时按 1 处理，不能除零
        assertEquals(400L, DecodeSizing.decodedBytes(10, 10, 0))
        // 屏幕预算为 0 属于非法配置：不崩即可（会被夹成 1，于是按 1×1 目标一路降采样）
        val s = DecodeSizing.sampleSize(100, 100, 0, 0, 1 shl 20)
        assertTrue("必须是合法采样率：$s", s in 1..64 && (s and (s - 1)) == 0)
    }

    // ============ R8：页缓存容量自适应（弱机友好）============

    @Test
    fun cacheBudget_lowRamShrinksAndIsClamped() {
        // 低内存机：比例降到 1/10，上限压到 48 MB，下限 8 MB
        assertEquals("200 MB 堆低内存机 → 20 MB", 20 shl 20, DecodeSizing.cacheBudget(200L shl 20, lowRam = true))
        assertEquals("1 GB 堆低内存机也封顶 48 MB", 48 shl 20, DecodeSizing.cacheBudget(1024L shl 20, lowRam = true))
        assertEquals("极小的 64 MB 堆保底 8 MB", 8 shl 20, DecodeSizing.cacheBudget(64L shl 20, lowRam = true))
    }

    @Test
    fun cacheBudget_normalKeepsRatioButAddsCeiling() {
        // 普通机：堆/6，同时新增 96 MB 上限（大堆设备不再无限放大）
        assertEquals("192 MB 堆 → 32 MB（旧行为）", 32 shl 20, DecodeSizing.cacheBudget(192L shl 20, lowRam = false))
        assertEquals("512 MB 堆 → 85 MB（旧行为）", (512 shl 20) / 6, DecodeSizing.cacheBudget(512L shl 20, lowRam = false))
        assertEquals("1 GB 堆封顶 96 MB", 96 shl 20, DecodeSizing.cacheBudget(1024L shl 20, lowRam = false))
    }

    @Test
    fun cacheBudget_lowRamNeverExceedsNormal() {
        // 回归护栏：低内存档在任何堆大小下都不允许比普通档更"贪"
        for (heapMb in listOf(64L, 128L, 192L, 512L, 1024L, 4096L)) {
            val h = heapMb shl 20
            assertTrue("堆 $heapMb MB", DecodeSizing.cacheBudget(h, lowRam = true) <= DecodeSizing.cacheBudget(h, lowRam = false))
        }
    }

    @Test
    fun prefetchSpan_lowRamDropsToOne() {
        assertEquals("低内存机只预取相邻 1 页", 1, DecodeSizing.prefetchSpan(lowRam = true))
    }

    @Test
    fun prefetchSpan_regularKeepsTwo() {
        assertEquals("普通机预取相邻 2 页", 2, DecodeSizing.prefetchSpan(lowRam = false))
    }

    @Test
    fun prefetchSpanResultStaysInLegalBand() {
        // 跨度恒在 1..2；调用方再按既有 60% 缓存守卫与边界裁剪兜底，不允许越出档位
        for (lowRam in listOf(true, false)) {
            val span = DecodeSizing.prefetchSpan(lowRam)
            assertTrue("lowRam=$lowRam 跨度应在 1..2", span in 1..2)
        }
    }

    @Test
    fun neverGoesBeyondThirtyTwo() {
        // 极端输入（超长条漫）也要在有限步内收敛
        val s = DecodeSizing.sampleSize(4000, 200000, 2560, 1440, byteCap = 1)
        assertTrue(s <= 32)
    }

    // ============ F2：快速滑动时的两段式解码 ============

    @Test
    fun previewSampleIsNeverFinerThanFull() {
        val fine = 1   // 小页：正式 sample=1
        assertEquals("1/4 采样（像素量 1/16）", 4, DecodeSizing.previewSample(fine))
        assertEquals("正式已是 4 时预览不更细", 4, DecodeSizing.previewSample(4))
        assertEquals("正式更粗时保持更粗", 8, DecodeSizing.previewSample(8))
        assertEquals("非法输入按 1 处理", 4, DecodeSizing.previewSample(0))
    }

    @Test
    fun shouldPreviewOnlyWhileScrollingAndNotCached() {
        assertTrue("滚动中 + 未缓存全清 → 值得先给预览", DecodeSizing.shouldPreview(scrolling = true, alreadyFull = false))
        assertFalse("已缓存全清就不必再预览", DecodeSizing.shouldPreview(scrolling = true, alreadyFull = true))
        assertFalse("没在滚动就直接解全清", DecodeSizing.shouldPreview(scrolling = false, alreadyFull = false))
        assertFalse(DecodeSizing.shouldPreview(scrolling = false, alreadyFull = true))
    }

    // ---- 分辨率档位 → 解码目标尺寸（运行时换档要能重算，不能构造时冻结）----

    @Test
    fun targetSize_followsResolutionScale() {
        assertEquals(2160, DecodeSizing.targetWidth(1080, 2))   // 默认 2×
        assertEquals(1080, DecodeSizing.targetWidth(1080, 1))   // 省流量 1×
        assertEquals(3240, DecodeSizing.targetWidth(1080, 3))   // 高清 3×
        assertEquals(108000, DecodeSizing.targetWidth(1080, 100)) // 原图：屏幕预算放开，靠单页内存上限兜底
    }

    @Test
    fun targetSize_hasMinimumFloor() {
        // 小屏也保证最低预算（与旧实现 720×1280 下限一致）
        assertEquals(720, DecodeSizing.targetWidth(480, 1))
        assertEquals(1280, DecodeSizing.targetHeight(640, 1))
        assertEquals(1440, DecodeSizing.targetHeight(720, 2))
    }

    @Test
    fun targetSize_invalidScaleFallsBackToFloor() {
        // 非法倍率（0/负）按 1× 处理，绝不产生 0 宽目标
        assertEquals(720, DecodeSizing.targetWidth(480, 0))
        assertEquals(1280, DecodeSizing.targetHeight(640, -3))
    }}
