package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C1「整本离线预增强」纯逻辑层（`OfflineEnhance`）。
 *
 * 盯住两件事：
 * 1. **只存真会被增强的页** —— 否则等于把"不需要增强的页"也占一份磁盘；
 * 2. 目录/文件名必须**与 key 一一对应**且**档位隔离** —— 不然换书串味、
 *    或「锐化」的结果把「AI 超分」的盖掉。
 */
class OfflineEnhanceTest {

    private val screenW = 1280
    private val screenH = 720

    // ---------- estimateGain（与阅读端 resetToFit 同口径） ----------

    @Test
    fun estimateGain_fitWidthUsesWidthAxis() {
        // 400×600 页在 1280 宽的屏上、按宽度适配：gain = 1280/400 = 3.2
        assertEquals(3.2f, OfflineEnhance.estimateGain(400, 600, screenW, screenH, fitWidth = true), 1e-4f)
    }

    @Test
    fun estimateGain_fitScreenTakesSmallerAxis() {
        // 同一页按整页适配：min(3.2, 720/600=1.2) = 1.2
        assertEquals(1.2f, OfflineEnhance.estimateGain(400, 600, screenW, screenH, fitWidth = false), 1e-4f)
    }

    @Test
    fun estimateGain_degenerateIsZero() {
        assertEquals(0f, OfflineEnhance.estimateGain(0, 600, screenW, screenH, false), 1e-6f)
        assertEquals(0f, OfflineEnhance.estimateGain(400, 0, screenW, screenH, false), 1e-6f)
        assertEquals(0f, OfflineEnhance.estimateGain(400, 600, 0, screenH, false), 1e-6f)
    }

    // ---------- shouldStore ----------

    @Test
    fun shouldStore_lowResPageIsWorthStoring() {
        // 真·低清页（会被放大 1.2 倍显示）→ 值得存
        assertTrue(
            OfflineEnhance.shouldStore(
                400, 600, screenW, screenH, fitWidth = false,
                level = SuperRes.LEVEL_SHARPEN, gpuMinGain = SuperRes.GPU_MIN_GAIN_DEFAULT, maxPixels = 0
            )
        )
    }

    @Test
    fun shouldStore_largePageIsNotStored() {
        // 2000×3000 的页在 1280 屏上是**缩小**显示（gain < 1）→ 阅读时不会增强，不必存
        assertFalse(
            OfflineEnhance.shouldStore(
                2000, 3000, screenW, screenH, fitWidth = false,
                level = SuperRes.LEVEL_SHARPEN, maxPixels = 0
            )
        )
    }

    @Test
    fun shouldStore_offLevelNeverStores() {
        assertFalse(
            OfflineEnhance.shouldStore(
                400, 600, screenW, screenH, fitWidth = true,
                level = SuperRes.LEVEL_OFF, maxPixels = 0
            )
        )
    }

    @Test
    fun shouldStore_respectsPixelCap() {
        // 页像素超过上限（SuperResRenderer 会跳过）→ 存了也没用
        assertFalse(
            OfflineEnhance.shouldStore(
                3000, 4000, screenW, screenH, fitWidth = true,
                level = SuperRes.LEVEL_SHARPEN, maxPixels = 1_000_000
            )
        )
    }

    @Test
    fun shouldStore_gpuLevelNeedsHigherGain() {
        // gain = 1.0（400×600 页在 1280×600 视口里按整页适配）：
        // 锐化档门槛 0.95 → 存；AI 档门槛 1.2 → 不存
        assertTrue(
            OfflineEnhance.shouldStore(
                400, 600, screenW, 600, fitWidth = false,
                level = SuperRes.LEVEL_SHARPEN, maxPixels = 0
            )
        )
        assertFalse(
            OfflineEnhance.shouldStore(
                400, 600, screenW, 600, fitWidth = false,
                level = SuperRes.LEVEL_GPU, maxPixels = 0
            )
        )
        // gain = 1.2 时 AI 档才够（与 SuperRes.minGainFor 同口径）
        assertEquals(1.2f, OfflineEnhance.estimateGain(400, 600, screenW, screenH, fitWidth = false), 1e-4f)
        assertTrue(OfflineEnhance.shouldStore(400, 600, screenW, screenH, false, SuperRes.LEVEL_GPU, maxPixels = 0))
    }

    // ---------- 命名（目录隔离 / 一一对应） ----------

    @Test
    fun dirName_isStableAndFilesystemSafe() {
        val a = OfflineEnhance.dirName("content://com.x/漫画 第1话.cbz")
        assertEquals("同一 key 必须给出同一目录名", a, OfflineEnhance.dirName("content://com.x/漫画 第1话.cbz"))
        assertEquals("MD5 → 32 位十六进制", 32, a.length)
        assertTrue("只含 [0-9a-f]，可安全做目录名", a.all { it in '0'..'9' || it in 'a'..'f' })
        assertTrue("不同 key 不能撞目录", a != OfflineEnhance.dirName("content://com.x/漫画 第2话.cbz"))
    }

    @Test
    fun levelDir_isolatesTiers() {
        // ★ 同书不同档位必须是不同目录，否则「锐化」结果会盖掉「AI 超分」
        assertTrue(OfflineEnhance.levelDir(SuperRes.LEVEL_SHARPEN) != OfflineEnhance.levelDir(SuperRes.LEVEL_GPU))
        assertEquals("L2", OfflineEnhance.levelDir(SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun levelDir_defaultBackend_keepsLegacyPath() {
        // ★ 抽后端接口不能改变默认后端的落盘路径：
        //   C1 已经落盘的结果在升级后必须继续有效（否则用户设备上白算一遍）
        assertEquals(
            OfflineEnhance.levelDir(SuperRes.LEVEL_ENHANCE),
            OfflineEnhance.levelDir(OfflineEnhance.DEFAULT_BACKEND, SuperRes.LEVEL_ENHANCE),
        )
        assertEquals("L2", OfflineEnhance.levelDir(OfflineEnhance.DEFAULT_BACKEND, SuperRes.LEVEL_ENHANCE))
    }

    @Test
    fun levelDir_otherBackend_isIsolatedFromDefault() {
        // 同页在不同后端下是两张不同的图 → 目录必须物理隔离，且不能等于默认后端的路径
        val cpu = OfflineEnhance.levelDir(OfflineEnhance.DEFAULT_BACKEND, SuperRes.LEVEL_ENHANCE)
        val cnn = OfflineEnhance.levelDir("esrgan", SuperRes.LEVEL_ENHANCE)
        assertTrue("非默认后端不能落进默认目录", cnn != cpu)
        assertTrue("后端 id 要能看出来", cnn.contains("esrgan"))
        assertTrue("档位也要能看出来", cnn.contains("2"))
        // 两个非默认后端之间也不能撞
        assertTrue(OfflineEnhance.levelDir("esrgan", 2) != OfflineEnhance.levelDir("colorize", 2))
    }

    @Test
    fun fileName_isIndexedJpeg() {
        assertEquals("7.jpg", OfflineEnhance.fileName(7))
        assertEquals("0.jpg", OfflineEnhance.fileName(0))
    }
}
