package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    @Test
    fun cacheKeyComposesPrefixAndSentenceThroughSharedHelper() {
        // 单句与批量两条入口必须经同一个 [PageTranslator.cacheKey] 拼键：
        // 分隔符与前缀口径只在一处定义，避免一边写回 `v0s<hash>|…`、另一边按裸 `v0|…` 查。
        assertEquals("v0|おはよう", PageTranslator.cacheKey(PageTranslator.cacheVariant(0, false, ""), "おはよう"))
        val polite = PageTranslator.cacheVariant(0, false, "用敬语")
        assertEquals("$polite|x", PageTranslator.cacheKey(polite, "x"))
        // A/B 停用内置表时版本为 -1，键前缀同样走同一套组合
        assertEquals("v-1|x", PageTranslator.cacheKey(PageTranslator.cacheVariant(-1, false, ""), "x"))
    }

    @Test
    fun cloudFatalStatusOnlyTreatsAuthAndConfigCodesAsFatal() {
        // 硬错误分类按本次 HTTP 状态码走，随返回值带出；401/403/404 才是不可恢复的配置错误。
        assertTrue(PageTranslator.cloudFatalStatus(401))
        assertTrue(PageTranslator.cloudFatalStatus(403))
        assertTrue(PageTranslator.cloudFatalStatus(404))
        assertFalse(PageTranslator.cloudFatalStatus(200))
        assertFalse(PageTranslator.cloudFatalStatus(429))
        assertFalse(PageTranslator.cloudFatalStatus(500))
        assertFalse(PageTranslator.cloudFatalStatus(503))
    }

    @Test
    fun cloudFatalAllOnlyTreatsEveryEndpointAsFatal() {
        // 多端点聚合：只有全部尝试过的端点都是配置类硬错误才 fatal；任一传输类失败/成功
        // 都算可降级，不能被首选端点的 401 连累把整页兜底跳过。
        assertTrue("单端点硬错误仍是 fatal（保持 368 原意）", PageTranslator.cloudFatalAll(listOf(true)))
        assertFalse("混合失败：有传输类失败就不算 fatal，允许降级", PageTranslator.cloudFatalAll(listOf(true, false)))
        assertFalse("纯传输失败不拦降级", PageTranslator.cloudFatalAll(listOf(false)))
        assertFalse("一次都没尝试不算 fatal", PageTranslator.cloudFatalAll(emptyList()))
    }
}