package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 取图请求头的合并规则。
 *
 * 这条 bug 的现象是"**能搜到、目录也正常，但阅读/下载时图是空的**"：
 * 搜索/详情一直带着源自定义的 UA/头，取图却只带规则里的 `@Header:{...}` + Referer，
 * 而 OkHttp 默认 UA 是 `okhttp/4.x` —— 站点对图片单独校验 UA 时直接 403。
 * 快照里 484 个源有 188 个（38.8%）带自定义 UA 或头。
 */
class ImageHeadersTest {

    @Test
    fun sourceUserAgentIsCarriedToImageRequest() {
        // 核心用例：源里写了 UA，取图请求必须带上（而不是 okhttp/4.x）
        val h = ImageHeaders.merge(mapOf("User-Agent" to "MyApp/1.0"), emptyMap(), "http://x/c/1")
        assertEquals("MyApp/1.0", h["User-Agent"])
        assertEquals("http://x/c/1", h["Referer"])
    }

    @Test
    fun ruleHeaderOverridesSourceHeader() {
        // 规则里的 @Header 比源级更具体 → 规则赢
        val h = ImageHeaders.merge(
            mapOf("User-Agent" to "SourceUA", "X-A" to "1"),
            mapOf("User-Agent" to "RuleUA"),
            null,
        )
        assertEquals("RuleUA", h["User-Agent"])
        assertEquals("1", h["X-A"])
    }

    @Test
    fun ruleCanExplicitlyDropAHeaderWithNone() {
        // 规则里写 none = 明确不带这个头（规则源习惯）
        val h = ImageHeaders.merge(
            mapOf("User-Agent" to "UA", "Referer" to "http://a"),
            mapOf("Referer" to "none"),
            "http://fallback",
        )
        assertFalse("写了 none 就要真的去掉", h.keys.any { it.equals("Referer", ignoreCase = true) })
        assertEquals(1, h.size)
    }

    @Test
    fun existingRefererIsNotOverwritten() {
        // 规则里特意写了防盗链 Referer → 不能被默认 Referer 覆盖
        val h = ImageHeaders.merge(
            mapOf("Referer" to "http://source-site/"),
            mapOf("Referer" to "http://hotlink-ok/"),
            "http://chapter-url",
        )
        assertEquals("http://hotlink-ok/", h["Referer"])
    }

    @Test
    fun blankValuesAreNotPropagated() {
        val h = ImageHeaders.merge(
            mapOf("User-Agent" to "", "X-B" to "  ", "X-C" to "ok"),
            emptyMap(),
            null,
        )
        assertFalse(h.containsKey("User-Agent"))
        assertFalse(h.containsKey("X-B"))
        assertEquals("ok", h["X-C"])
    }

    @Test
    fun emptyEverythingYieldsEmptyMap() {
        assertTrue(ImageHeaders.merge(emptyMap(), emptyMap(), null).isEmpty())
    }

    @Test
    fun refererIsCaseInsensitiveToRule() {
        val h = ImageHeaders.merge(emptyMap(), mapOf("referer" to "http://r/"), "http://fallback")
        assertEquals("http://r/", h["referer"])
        assertFalse("已有小写 referer 时不该再加一个 Referer", h.containsKey("Referer"))
    }

    /** R35：规则 none / 覆盖必须忽略大小写，避免源级头残留或同时出现两个同名头。 */
    @Test
    fun ruleRemovalAndOverrideAreCaseInsensitive() {
        val dropped = ImageHeaders.merge(
            mapOf("Referer" to "http://a", "X-Keep" to "1"),
            mapOf("referer" to "none"),
            "http://fallback",
        )
        assertFalse(dropped.keys.any { it.equals("Referer", ignoreCase = true) })
        assertEquals(1, dropped.size)

        val overridden = ImageHeaders.merge(
            mapOf("User-Agent" to "SourceUA", "X-Keep" to "1"),
            mapOf("user-agent" to "RuleUA"),
            null,
        )
        assertEquals(1, overridden.keys.count { it.equals("User-Agent", ignoreCase = true) })
        assertEquals("RuleUA", overridden["user-agent"])
    }
}
