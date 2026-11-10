package com.dsh.comic.translate

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 整本翻译「越跑越生肉」的回归测试（2026-11-10）。
 *
 * 现象：手动把第 12 页翻出 5 处译文，跑一次「翻译整本」后同一页只剩 1 处，
 * 而且每跑一次更差。
 *
 * 根因：`TranslateStore.savePage` 是**整页覆盖写**，而 OCR 每次识别的气泡集合
 * 并不完全一致（同一页这次 5 块、下次 2 块）。覆盖写会用"这次认到的"替换掉
 * "上次已翻好的"，译文就一点点被抹掉了。
 *
 * 修复：保存时**合并**——旧气泡与旧译文保留，新结果只做补充（按矩形重叠去重）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslateStoreMergeTest {

    private val ctx = RuntimeEnvironment.getApplication()
    private val book = "merge-test-book"

    private fun bubble(l: Int, t: Int, text: String) =
        Bubble(rect = Rect(l, t, l + 100, t + 100), text = text, lines = listOf(text), vertical = false)

    @Test
    fun rerunFindingFewerBubbles_keepsEarlierTranslations() {
        val a = bubble(0, 0, "おはよう")
        val b = bubble(200, 200, "こんにちは")
        TranslateStore.savePage(
            ctx, book, 0, listOf(a, b),
            mapOf("おはよう" to "早上好", "こんにちは" to "你好"),
        )

        // 第二次只认出一个气泡（真机上很常见），且同一句给了新译文
        TranslateStore.savePage(ctx, book, 0, listOf(a), mapOf("おはよう" to "早安"))

        val page = TranslateStore.load(ctx, book)[0]
        assertNotNull(page)
        assertEquals("旧气泡必须保留", 2, page!!.bubbles.size)
        assertEquals("新译文生效", "早安", page.zh["おはよう"])
        assertEquals("旧译文不能被抹掉", "你好", page.zh["こんにちは"])
    }

    @Test
    fun emptyOcrResult_doesNotWipePage() {
        val a = bubble(0, 0, "ありがとう")
        TranslateStore.savePage(ctx, book, 1, listOf(a), mapOf("ありがとう" to "谢谢"))

        // 整本跑批对「没日文」的页会落一条空记录（用来标记已处理）——
        // 这不该把已经翻好的页清空。
        TranslateStore.savePage(ctx, book, 1, emptyList(), emptyMap())

        val page = TranslateStore.load(ctx, book)[1]
        assertNotNull(page)
        assertEquals(1, page!!.bubbles.size)
        assertEquals("谢谢", page.zh["ありがとう"])
    }

    @Test
    fun sameSpotDeduplicatesInsteadOfStackingOverlappingTranslations() {
        // 同一位置、文字略不同（OCR 抖动）：不该叠成两个框
        val a = bubble(300, 300, "かんけい")
        val a2 = bubble(300, 300, "かんけい!")
        TranslateStore.savePage(ctx, book, 2, listOf(a), mapOf("かんけい" to "关系"))
        TranslateStore.savePage(ctx, book, 2, listOf(a2), mapOf("かんけい!" to "关系啊"))

        val page = TranslateStore.load(ctx, book)[2]!!
        assertEquals("重叠气泡应去重", 1, page.bubbles.size)
        assertEquals(2, page.zh.size)   // 译文按文本 key 保留两份，不影响渲染
    }
}
