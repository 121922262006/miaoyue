package com.dsh.comic.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * R60 / B-03：镜像 failover 纯逻辑 + 运行时切换 / 钉住 / 记忆。
 */
class MirrorFailoverTest {

    @Before
    fun setUp() {
        MirrorFailover.resetForTest()
    }

    private class RecordingFetcher(
        val failOrigins: Set<String>,
        val body: String,
    ) : Fetcher {
        val urls = mutableListOf<String>()
        override suspend fun getString(url: String, headers: Map<String, String>?, charset: String?): String {
            urls.add(url)
            if (MirrorFailover.originOf(url) in failOrigins) {
                throw FetchException("UnknownHostException: $url")
            }
            return body
        }
        override suspend fun getBytes(url: String, headers: Map<String, String>?): ByteArray =
            getString(url, headers, null).toByteArray(Charsets.UTF_8)
        override suspend fun send(request: SourceRequest, headers: Map<String, String>?): ByteArray =
            getString(request.url, headers, null).toByteArray(Charsets.UTF_8)
    }

    private fun src(
        url: String = "https://a.example.com",
        mirrors: List<String> = listOf("https://b.example.com", "https://c.example.com"),
        pinned: String = "",
        last: String = "",
    ) = ComicSource(
        id = "s1",
        name = "源",
        url = url,
        rules = RuleSet().apply {
            apply(mapOf("contentUrl" to "img.pic@src"))
        },
    ).also {
        it.mirrors = mirrors.toMutableList()
        it.pinnedMirror = pinned
        it.lastMirror = last
    }

    @Test
    fun normalizeBase_trimSchemeAndTrailingSlash() {
        assertEquals("https://a.example.com", MirrorFailover.normalizeBase("  https://a.example.com/  "))
        assertEquals("http://b.example.com", MirrorFailover.normalizeBase("http://b.example.com"))
        assertEquals("", MirrorFailover.normalizeBase("ftp://x"))
        assertEquals("", MirrorFailover.normalizeBase("   "))
    }

    @Test
    fun candidates_autoPrimaryThenMirrorsDedup() {
        val c = MirrorFailover.candidates(
            "https://a.example.com/",
            listOf("https://b.example.com/", "https://a.example.com", "https://c.example.com"),
        )
        assertEquals(listOf("https://a.example.com", "https://b.example.com", "https://c.example.com"), c)
    }

    @Test
    fun candidates_lastGoodMirrorGoesFirst() {
        val c = MirrorFailover.candidates(
            "https://a.example.com",
            listOf("https://b.example.com", "https://c.example.com"),
            "",
            "https://c.example.com/",
        )
        assertEquals(listOf("https://c.example.com", "https://a.example.com", "https://b.example.com"), c)
    }

    @Test
    fun candidates_pinnedOnlyNeverFallsBack() {
        val c = MirrorFailover.candidates(
            "https://a.example.com",
            listOf("https://b.example.com", "https://c.example.com"),
            "https://b.example.com/",
            "https://c.example.com",
        )
        assertEquals(listOf("https://b.example.com"), c)
    }

    @Test
    fun rewriteTo_keepsPathQueryFragment() {
        assertEquals(
            "https://b.example.com/comic/1?p=2#top",
            MirrorFailover.rewriteTo("https://a.example.com/comic/1?p=2#top", "https://b.example.com/"),
        )
    }

    @Test
    fun rebase_onlyRewritesKnownSiteOrigins() {
        val known = MirrorFailover.knownBases("https://a.example.com", listOf("https://b.example.com"))
        assertEquals(
            "https://b.example.com/ch/1",
            MirrorFailover.rebase("https://a.example.com/ch/1", known, "https://b.example.com"),
        )
        assertEquals(
            "https://b.example.com/ch/1",
            MirrorFailover.rebase("https://b.example.com/ch/1", known, "https://b.example.com"),
        )
        // 外部图床不动
        assertEquals(
            "https://cdn.other.com/x.jpg",
            MirrorFailover.rebase("https://cdn.other.com/x.jpg", known, "https://b.example.com"),
        )
    }

    @Test
    fun isReachableError_transportAndGatewayOnly() {
        assertTrue(MirrorFailover.isReachableError(FetchException("UnknownHostException: https://a")))
        assertTrue(MirrorFailover.isReachableError(FetchException("ConnectException: refused")))
        assertTrue(MirrorFailover.isReachableError(FetchException("HTTP 503 for https://a")))
        assertTrue(MirrorFailover.isReachableError(java.net.SocketTimeoutException("read timed out")))
        assertFalse(MirrorFailover.isReachableError(FetchException("HTTP 403 for https://a")))
        assertFalse(MirrorFailover.isReachableError(FetchException("HTTP 404 for https://a")))
    }

    @Test
    fun runtime_failsOverToMirrorAndRebasesPageUrls() = runBlocking {
        val fetcher = RecordingFetcher(setOf("https://a.example.com"), """<html><body><img class="pic" src="/img/1.jpg"></body></html>""")
        val rt = SourceRuntime(src(), fetcher)
        val imgs = rt.images("https://a.example.com/ch/1")
        assertEquals(listOf("https://b.example.com/img/1.jpg"), imgs)
        assertEquals("https://b.example.com/ch/1", rt.rebase("https://a.example.com/ch/1"))
        assertTrue(fetcher.urls.first().startsWith("https://a.example.com"))
        assertTrue(fetcher.urls.all { it.startsWith("https://b.example.com") || it.startsWith("https://a.example.com") })
        assertEquals("https://b.example.com", MirrorFailover.lastGood("s1"))
    }

    @Test
    fun runtime_pinnedDoesNotFailOver() = runBlocking {
        val fetcher = RecordingFetcher(setOf("https://b.example.com"), """<html></html>""")
        val rt = SourceRuntime(src(pinned = "https://b.example.com"), fetcher)
        val err = runCatching { rt.images("https://a.example.com/ch/1") }.exceptionOrNull()
        assertTrue(err is FetchException)
        assertTrue(fetcher.urls.isNotEmpty())
        assertTrue(fetcher.urls.all { it.startsWith("https://b.example.com") })
    }

    @Test
    fun runtime_lastGoodRememberedAndPrimarySuccessClearsIt() = runBlocking {
        val failingPrimary = RecordingFetcher(setOf("https://a.example.com"), """<html></html>""")
        SourceRuntime(src(), failingPrimary).images("https://a.example.com/ch/1")
        assertEquals("https://b.example.com", MirrorFailover.lastGood("s1"))
        // 第二次直接先走 b，不再先撞主域
        val second = RecordingFetcher(emptySet(), """<html></html>""")
        SourceRuntime(src(), second).images("https://a.example.com/ch/1")
        assertTrue(second.urls.first().startsWith("https://b.example.com"))

        // 主域恢复（清掉进程记忆后重新从主域试）：清掉记忆，回到主域优先
        MirrorFailover.resetForTest()
        val ok = RecordingFetcher(emptySet(), """<html></html>""")
        val s = src()
        SourceRuntime(s, ok).images("https://a.example.com/ch/1")
        assertEquals("", s.lastMirror)
        assertEquals("", MirrorFailover.lastGood("s1"))
    }

    @Test
    fun json_roundTripKeepsMirrorsAndPin() {
        val s = src(pinned = "https://b.example.com", last = "https://c.example.com")
        val back = ComicSource.fromJson(s.toJson())
        assertEquals(listOf("https://b.example.com", "https://c.example.com"), back.mirrors)
        assertEquals("https://b.example.com", back.pinnedMirror)
        assertEquals("https://c.example.com", back.lastMirror)
        // 老 JSON 无 mirrors 字段：向后兼容
        val old = ComicSource.fromJson(mapOf("id" to "x", "url" to "https://a.example.com", "name" to "老源"))
        assertTrue(old.mirrors.isEmpty())
        assertEquals("", old.pinnedMirror)
    }
}
