package com.dsh.comic.tasks

import android.graphics.Rect
import com.dsh.comic.translate.Bubble
import com.dsh.comic.translate.PageTranslation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「这页算不算已翻译」的判据单测（P2-2）。
 *
 * 这个判据决定重跑一本时哪些页被快进跳过。判错的代价不是多算一次，
 * 而是**这页永远不会再翻** —— 用户看到的就是「重跑一遍还是生肉」。
 *
 * 2026-11-16 之前这里判的是 `bubbles.isNotEmpty()`，于是「OCR 认出气泡、
 * 但四级通道全挂（zh 是空 map）」的页被判成已处理。这个测试就是钉住那个 bug。
 */
class TranslateRunnerSkipTest {

    private fun bubble(text: String) = Bubble(
        rect = Rect(0, 0, 10, 10),
        text = text,
        lines = listOf(text),
        vertical = false,
    )

    private fun page(bubbles: List<Bubble>, zh: Map<String, String>) = PageTranslation(
        index = 0,
        bubbles = bubbles,
        zh = zh,
        rendered = null,
        updatedAt = 0L,
    )

    @Test
    fun noBubbles_isNotTranslated() {
        // 0 气泡 = 这页没字，重跑也不会有（2026-11-11 的真机事故）
        assertFalse(TranslateRunner.isTranslated(page(emptyList(), emptyMap())))
    }

    @Test
    fun bubblesButEmptyZh_isNotTranslated() {
        // ← 2026-11-16 修的 bug：四个通道全挂时 zh 是空 map，
        //   旧判据只看 bubbles 非空就快进跳过，这页永远补不回来。
        assertFalse(
            TranslateRunner.isTranslated(
                page(listOf(bubble("おはよう"), bubble("元気？")), emptyMap())
            )
        )
    }

    @Test
    fun bubblesButAllBlankZh_isNotTranslated() {
        // 有 key 但值全是空白（模型返回了一堆空行）同样算没翻出来
        assertFalse(
            TranslateRunner.isTranslated(
                page(listOf(bubble("おはよう")), mapOf("おはよう" to "  "))
            )
        )
    }

    @Test
    fun oneRealTranslation_isTranslated() {
        assertTrue(
            TranslateRunner.isTranslated(
                page(listOf(bubble("おはよう")), mapOf("おはよう" to "早上好"))
            )
        )
    }

    @Test
    fun partialTranslation_isTranslated() {
        // 一页 5 个气泡只译出 2 个：算「翻过」，不该每轮重烧一遍 OCR/算力。
        // 剩下的空缺由「重翻本页」这类显式操作补，不靠自动重跑。
        assertTrue(
            TranslateRunner.isTranslated(
                page(
                    listOf(bubble("a"), bubble("b"), bubble("c")),
                    mapOf("a" to "甲", "b" to "  ", "c" to ""),
                )
            )
        )
    }
}
