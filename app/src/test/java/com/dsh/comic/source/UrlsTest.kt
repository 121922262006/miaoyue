package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Test

/** [Urls.resolve] 边界：重点覆盖 Dart `Uri.resolve` 与 Java `URI.resolve` 的分歧点。 */
class UrlsTest {

    private val base = "https://m.example.com/comic/1/1"

    @Test
    fun queryOnlyRef_keepsFullPath() {
        // 分歧点：Java 会砍掉末段 "1"，Dart 不会
        assertEquals("https://m.example.com/comic/1/1?part=2", Urls.resolve(base, "?part=2"))
    }

    @Test
    fun fragmentOnlyRef_replacesFragment() {
        assertEquals("https://m.example.com/comic/1/1#p3", Urls.resolve(base, "#p3"))
        assertEquals("https://m.example.com/comic/1/1#new", Urls.resolve("$base#old", "#new"))
    }

    @Test
    fun queryRef_dropsBaseQuery() {
        assertEquals("https://m.example.com/search?a=1", Urls.resolve("https://m.example.com/search?p=9", "?a=1"))
    }

    @Test
    fun absoluteAndProtocolRelative() {
        assertEquals("https://img.example.com/a.jpg", Urls.resolve(base, "https://img.example.com/a.jpg"))
        assertEquals("https://cdn.example.com/a.jpg", Urls.resolve(base, "//cdn.example.com/a.jpg"))
    }

    @Test
    fun rootRelativeAndDotSegments() {
        assertEquals("https://m.example.com/img/a.jpg", Urls.resolve(base, "/img/a.jpg"))
        assertEquals("https://m.example.com/comic/1/a.jpg", Urls.resolve(base, "a.jpg"))
        assertEquals("https://m.example.com/comic/a.jpg", Urls.resolve(base, "../a.jpg"))
    }

    @Test
    fun emptyRef_returnsBase() {
        assertEquals(base, Urls.resolve(base, ""))
        assertEquals(base, Urls.resolve(base, "   "))
    }
}
