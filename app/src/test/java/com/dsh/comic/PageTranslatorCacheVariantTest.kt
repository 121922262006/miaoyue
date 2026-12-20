package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 句子缓存键变体前缀的契约。
 *
 * ★ 为什么需要：键原来只有 `v<术语表版本>` + history 标记。用户改了「翻译风格」
 *   后缀后重翻，每句都命中后缀为空时的旧译文 —— 开关等于完全没生效，而 App 内
 *   没有清句子缓存的入口（「清除本书译文」只清渲染用的 TranslateStore）。
 *   修法是把后缀塞进键前缀；前缀格式一旦漂移，**老用户的缓存全部失效**
 *   （不是功能错误，是白烧一遍翻译），所以向后兼容必须钉住。
 *
 * 注意归属：翻译链路在同一个文件里是**第二个顶层对象** `PageTranslator`
 * （`MangaOcr` 只管 OCR），别把打点/键函数加到错的对象上。
 */
class PageTranslatorCacheVariantTest {

    @Test
    fun emptySuffixKeepsLegacyPrefixByteForByte() {
        // 旧实现：fun keyOf(s) = "v$ver$histMark|$s" —— 这两个必须逐字节一致
        assertEquals("v3", PageTranslator.cacheVariant(ver = 3, hasHistory = false, styleSuffix = ""))
        assertEquals("v3h", PageTranslator.cacheVariant(ver = 3, hasHistory = true, styleSuffix = ""))
        assertEquals("v-1", PageTranslator.cacheVariant(ver = -1, hasHistory = false, styleSuffix = ""))
        // 拼回完整键，形状与旧代码一致
        assertEquals("v3|佐藤さん", PageTranslator.cacheVariant(3, false, "") + "|佐藤さん")
    }

    @Test
    fun suffixChangesThePrefix() {
        val plain = PageTranslator.cacheVariant(ver = 0, hasHistory = false, styleSuffix = "")
        val polite = PageTranslator.cacheVariant(ver = 0, hasHistory = false, styleSuffix = "用敬语")
        assertNotEquals("加了后缀必须换键，否则重翻命中旧译文", plain, polite)
        assertTrue(polite, polite.startsWith("v0s"))
    }

    @Test
    fun sameSuffixIsStableAndDifferentSuffixesDiffer() {
        val a1 = PageTranslator.cacheVariant(0, false, "用敬语")
        val a2 = PageTranslator.cacheVariant(0, false, "用敬语")
        val b = PageTranslator.cacheVariant(0, false, "更口语")
        assertEquals("同一后缀必须稳定（跨进程重启也要能命中自己写的缓存）", a1, a2)
        assertNotEquals("不同后缀不能互相命中", a1, b)
    }

    @Test
    fun historyAndSuffixCompose() {
        val both = PageTranslator.cacheVariant(2, hasHistory = true, styleSuffix = "用敬语")
        assertTrue(both, both.startsWith("v2hs"))
        assertEquals(both, PageTranslator.cacheVariant(2, hasHistory = true, styleSuffix = "用敬语"))
    }
}