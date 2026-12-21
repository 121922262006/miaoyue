package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [RemoteSources.normalize] —— 添加网络来源时**唯一**的输入校验。
 *
 * ## 为什么值得测
 * 早期实测：`RemoteAddActivity` 没走过真机，
 * 而它是添加网络来源的**唯一入口**。这里没法在测试里连服务器，但可以把
 * 「用户可能填成什么样 → 存进去是什么」这一层钉死 —— 地址错了，后面所有列目录都白搭。
 *
 * ## 一个真实踩到的坑
 * 老实现的去尾斜杠是 `while (u.endsWith("/")) u = u.dropLast(1)`，
 * 对 `"https://"` 会一路削到 `"https:"`（削到不以 `/` 结尾为止）。
 * 存下去就是一个连 URI 都解析不了的串。
 */
class RemoteSourceNormalizeTest {

    @Test
    fun addsHttpsWhenSchemeMissing() {
        assertEquals("https://example.com", RemoteSources.normalize("example.com"))
        assertEquals("https://dav.jianguoyun.com/dav", RemoteSources.normalize("dav.jianguoyun.com/dav"))
    }

    @Test
    fun keepsExplicitHttp() {
        assertEquals("http://192.168.1.10:8080", RemoteSources.normalize("http://192.168.1.10:8080"))
    }

    @Test
    fun normalizesUppercaseScheme() {
        // 大写 / 混写 scheme 归一为小写，不重复拼协议（否则会得到 https://HTTPS://host）
        assertEquals("https://dav.example.com/dav", RemoteSources.normalize("HTTPS://dav.example.com/dav"))
        assertEquals("http://192.168.1.10:5244", RemoteSources.normalize("Http://192.168.1.10:5244"))
    }

    @Test
    fun trimsWhitespace() {
        assertEquals("https://example.com", RemoteSources.normalize("  example.com  "))
        assertEquals("https://example.com", RemoteSources.normalize("\texample.com\n"))
    }

    @Test
    fun stripsTrailingSlashes() {
        assertEquals("https://example.com", RemoteSources.normalize("https://example.com/"))
        assertEquals("https://example.com/dav", RemoteSources.normalize("https://example.com/dav///"))
    }

    @Test
    fun doesNotStripTheSchemeSlashes() {
        // 老实现：https:// → https:/ → https:（存下去是不可解析的串）
        assertEquals("https://", RemoteSources.normalize("https://"))
        assertEquals("http://", RemoteSources.normalize("http://"))
    }

    @Test
    fun emptyInputStaysEmpty() {
        // 调用方（RemoteAddActivity.readUrl）会先判空并提示，这里只保证不产出一个假地址
        assertEquals("", RemoteSources.normalize(""))
        assertEquals("", RemoteSources.normalize("   "))
    }

    @Test
    fun rootPathKeepsSingleSlash() {
        // "https://host/" 去掉尾斜杠是 "https://host"，不能变成 "https://"
        assertEquals("https://host", RemoteSources.normalize("https://host/"))
    }

    @Test
    fun idempotent() {
        val once = RemoteSources.normalize("example.com/dav/")
        assertEquals("再规范化一次不该变", once, RemoteSources.normalize(once))
    }
}
