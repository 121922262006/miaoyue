package com.dsh.comic

import com.dsh.comic.llm.LlmModelManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 首次使用文案与一次性提示口径测试（v0.13.458）。
 *
 * 钉住三件事：
 * 1) 模型推荐与 [LlmModelManager.bundledModels] 清单同源（1.5B 默认、4B 8GB+、7B/8B 16GB 旗舰档实验）；
 * 2) 引导/空态/阅读器提示都提到「本地翻译模型」与「云端 LLM 翻译」两个真实入口名，不新造术语；
 * 3) 阅读器提示只在「已看过阅读习惯引导、未看过翻译提示、OCR 可用」时出现一次。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FirstUseCopyTest {

    @Test
    fun modelTiersMatchBundledModels() {
        val s = FirstUseCopy.modelTiers()
        val models = LlmModelManager.bundledModels()
        val rec = models.first { it.id == LlmModelManager.DEFAULT_RECOMMENDED_ID }
        val strong = models.first { it.id == "qwen3-4b-q4" }
        val sakura = models.first { it.id == "sakura-7b-iq4xs" }
        val qwen8 = models.first { it.id == "qwen3-8b-q4" }
        // 1.5B 默认推荐约 1.1 GB
        assertTrue(s, s.contains(rec.name.substringBefore(" · ")))
        assertTrue(s, s.contains("约 1.1 GB"))
        assertTrue(s, s.contains("默认推荐"))
        // 8GB+ 可选 4B
        assertTrue(s, s.contains(strong.name.substringBefore(" · ")))
        assertTrue(s, s.contains("8GB"))
        // 16GB 可试 7B/8B 旗舰档（实验，未真机验证）
        assertTrue(s, s.contains(sakura.name.substringBefore(" · ")))
        assertTrue(s, s.contains(qwen8.name.substringBefore(" · ")))
        assertTrue(s, s.contains("16GB"))
        assertTrue(s, s.contains("实验"))
        // 不把评测证伪/不投入的 1.7B、3B 当推荐
        assertFalse(s, s.contains("1.7B"))
        assertFalse(s, s.contains("3B"))
    }

    @Test
    fun allSurfacesMentionRealEntryNames() {
        val intro = FirstUseCopy.translateIntro()
        val empty = FirstUseCopy.emptyShelfHint()
        val tip = FirstUseCopy.translateTipBody()
        // 设置页真实入口名（Pages.kt 行标题）
        for (t in listOf(intro, empty, tip)) {
            assertTrue(t, t.contains("本地翻译模型"))
            assertTrue(t, t.contains("云端 LLM 翻译"))
        }
        assertTrue(intro, intro.contains("离线"))
        assertTrue(intro, intro.contains("日文原文会发送到该服务"))
        assertTrue(tip, tip.contains("翻译」按钮"))
        assertTrue(tip, tip.contains("长按"))
        // 引导/空态/提示里都给出默认推荐档，避免三处口径漂移
        for (t in listOf(intro, empty, tip)) {
            assertTrue(t, t.contains("Qwen2.5 1.5B (Q4)"))
            assertTrue(t, t.contains("Qwen3 4B (Q4)"))
            assertTrue(t, t.contains("Sakura 7B"))
            assertTrue(t, t.contains("Qwen3 8B"))
        }
    }

    @Test
    fun gigabytesUseDecimalUnitsConsistently() {
        // 与设置页同源：1.5B 实际 1_117_320_736 B → 约 1.1 GB（十进制，不再显示 1.0）
        assertEquals("1.1 GB", LlmModelManager.fmtGigabytes(1_117_320_736L))
        val models = LlmModelManager.bundledModels()
        assertEquals("2.5 GB", LlmModelManager.fmtGigabytes(models.first { it.id == "qwen3-4b-q4" }.approxBytes))
        assertEquals("4.3 GB", LlmModelManager.fmtGigabytes(models.first { it.id == "sakura-7b-iq4xs" }.approxBytes))
        assertEquals("5.0 GB", LlmModelManager.fmtGigabytes(models.first { it.id == "qwen3-8b-q4" }.approxBytes))
    }

    @Test
    fun tipShowsOnlyOnceAfterReaderOnboarding() {
        // 首次进阅读器：阅读习惯引导还没完成 → 不叠加翻译提示
        assertFalse(TranslateFirstRunTip.shouldShow(seen = false, readerOnboarded = false, ocrAvailable = true))
        // 习惯引导之后、未看过翻译提示 → 展示一次
        assertTrue(TranslateFirstRunTip.shouldShow(seen = false, readerOnboarded = true, ocrAvailable = true))
        // 看过之后不再展示
        assertFalse(TranslateFirstRunTip.shouldShow(seen = true, readerOnboarded = true, ocrAvailable = true))
        // 本机 OCR 不可用（顶栏翻译按钮隐藏）→ 不展示
        assertFalse(TranslateFirstRunTip.shouldShow(seen = false, readerOnboarded = true, ocrAvailable = false))
    }

    @Test
    fun tipSeenPrefRoundTripsAndIsIndependent() {
        val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        Prefs.setReaderOnboarded(ctx, true)
        Prefs.setTranslateTipSeen(ctx, false)
        assertTrue(Prefs.readerOnboarded(ctx))
        assertFalse("翻译提示标志独立于阅读习惯引导", Prefs.translateTipSeen(ctx))
        Prefs.setTranslateTipSeen(ctx, true)
        assertTrue(Prefs.translateTipSeen(ctx))
        assertEquals(FirstUseCopy.TRANSLATE_TIP_CLOSE, "知道了")
    }
}