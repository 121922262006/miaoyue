package com.dsh.comic.translate

import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-4 手动改译文的纯逻辑回归（2026-11-16）。
 *
 * 关键不变量：改一句不能丢别的译文、不能动气泡、必须清掉渲染图
 * （否则旧 jpg 还盖着旧字，用户以为改动没生效）。
 */
class TranslateManualEditTest {

    private fun page(
        zh: Map<String, String> = mapOf("おはよう" to "早上好", "こんにちは" to "你好"),
        rendered: String? = "12.jpg",
        updatedAt: Long = 1000L,
    ) = PageTranslation(
        index = 12,
        bubbles = listOf(
            Bubble(Rect(0, 0, 100, 40), "おはよう", listOf("おはよう"), false),
            Bubble(Rect(0, 50, 100, 90), "こんにちは", listOf("こんにちは"), false),
        ),
        zh = zh,
        rendered = rendered,
        updatedAt = updatedAt,
    )

    @Test
    fun editOneLine_keepsOthers() {
        val result = TranslateStore.applyManualEdit(page(), "おはよう", "早安")!!
        assertEquals("早安", result.zh["おはよう"])
        assertEquals("你好", result.zh["こんにちは"])
        assertEquals(2, result.zh.size)
    }

    @Test
    fun editOneLine_keepsBubbles() {
        val before = page()
        val result = TranslateStore.applyManualEdit(before, "おはよう", "早安")!!
        assertEquals(before.bubbles, result.bubbles)
        assertEquals(before.index, result.index)
    }

    @Test
    fun anyEdit_clearsRenderedImage() {
        // 改成新值 → 必须清图
        val changed = TranslateStore.applyManualEdit(page(), "おはよう", "早安")!!
        assertNull("改了字，旧渲染图必须失效", changed.rendered)

        // 即便填了和原来一样的值，也清图 —— 调用方约定"改过就重渲"，
        // 不然状态分叉（用户可能之前手动删过图，这里不能自作主张恢复旧文件名）
        val same = TranslateStore.applyManualEdit(page(), "おはよう", "早上好")!!
        assertNull(same.rendered)
    }

    @Test
    fun editUpdatesTimestamp() {
        val before = page(updatedAt = 1000L)
        val result = TranslateStore.applyManualEdit(before, "おはよう", "早安")!!
        assertTrue("updatedAt 应前进", result.updatedAt >= before.updatedAt)
    }

    @Test
    fun trimsInput() {
        val result = TranslateStore.applyManualEdit(page(), "おはよう", "  早安  ")!!
        assertEquals("早安", result.zh["おはよう"])
    }

    @Test
    fun unknownOriginal_returnsNull() {
        val result = TranslateStore.applyManualEdit(page(), "不存在的原文", "随便")
        assertNull("原文不在这一页，不能凭空加一条", result)
    }

    @Test
    fun editOnlyTouchedPage() {
        // 纯函数只接收单页，天然不碰其它页 —— 钉住"其它译文不变"作为副作用边界
        val p = page()
        val result = TranslateStore.applyManualEdit(p, "こんにちは", "您好")!!
        assertNotEquals(p.zh, result.zh)
        assertEquals("早上好", result.zh["おはよう"])
    }
}
