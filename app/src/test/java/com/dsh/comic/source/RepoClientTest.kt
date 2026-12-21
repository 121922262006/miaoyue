package com.dsh.comic.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 覆盖 RepoRef 解析、meta 读取与明文 store 解析。
 */
class RepoClientTest {

    private class FakeFetcher(private val routes: Map<String, String>) : Fetcher {
        val requested = mutableListOf<String>()
        override suspend fun getString(url: String, headers: Map<String, String>?, charset: String?): String {
            requested.add(url)
            return routes[url] ?: throw FetchException("no route for $url")
        }

        override suspend fun getBytes(url: String, headers: Map<String, String>?): ByteArray {
            requested.add(url)
            val v = routes[url] ?: throw FetchException("no route for $url")
            return v.toByteArray(Charsets.ISO_8859_1) // 测试里用 latin1 承载二进制
        }

        override suspend fun send(request: SourceRequest, headers: Map<String, String>?): ByteArray =
            getBytes(request.url, headers)
    }

    // ---------- RepoRef ----------

    @Test
    fun githubFullUrl() {
        val r = RepoRef.parse("https://github.com/acme/reader-sources")!!
        assertEquals("github", r.host)
        assertEquals("acme", r.user)
        assertEquals("reader-sources", r.repo)
        assertEquals(
            "https://raw.githubusercontent.com/acme/reader-sources/master/store",
            r.rawCandidates("store").first()
        )
    }

    @Test
    fun giteeUrl() {
        val r = RepoRef.parse("https://gitee.com/user/repo")!!
        assertEquals("gitee", r.host)
        assertEquals(
            "https://gitee.com/user/repo/raw/master/meta.json",
            r.rawCandidates("meta.json").first()
        )
    }

    @Test
    fun shorthandUserRepo() {
        val r = RepoRef.parse("acme/reader-sources")!!
        assertEquals("github.com/acme/reader-sources", r.canonical)
    }

    @Test
    fun unrecognizedReturnsNull_listUrlIsRecognized() {
        assertNull(RepoRef.parse("ftp://example.com/foo"))
        assertTrue(RepoRef.parse("https://example.com/foo")!!.isListUrl)
    }

    @Test
    fun jsdelivrFallbackCandidateExists() {
        val r = RepoRef.parse("github.com/u/r")!!
        assertTrue(r.rawCandidates("x").any { it.contains("cdn.jsdelivr.net") })
    }

    @Test
    fun dotGitSuffixAndWwwPrefix() {
        val r = RepoRef.parse("https://www.github.com/u/r.git")!!
        assertEquals("r", r.repo)
    }

    @Test
    fun parse_rejectsCredentialsInUrl() {
        // 带账号密码的地址不接受：凭证不该进仓库标识，避免被拼进后续请求
        assertNull(RepoRef.parse("https://user:pass@github.com/u/r"))
    }

    @Test
    fun parse_rejectsMalformedRepoSegments() {
        // 仓库路径不足两段、多段带杂符的写法都判不可识别
        assertNull(RepoRef.parse("github.com/u"))
        assertNull(RepoRef.parse("u/r/extra"))
        assertNull(RepoRef.parse("github.com/u/r@x"))
    }

    @Test
    fun parse_acceptsUppercaseScheme() {
        // scheme 大小写不敏感，HTTPS 直通应能正常解析
        val r = RepoRef.parse("HTTPS://github.com/u/r")!!
        assertEquals("github", r.host)
        assertEquals("u", r.user)
        assertEquals("r", r.repo)
    }

    // ---------- fetchMeta ----------

    @Test
    fun fetchMeta_readsVersionAndAuto() = runBlocking {
        val client = RepoClient(
            FakeFetcher(
                mapOf(
                    "https://raw.githubusercontent.com/u/r/master/meta.json" to
                        """{"ruleId":"1","ruleVersion":42,"ruleAuto":true}"""
                )
            )
        )
        val meta = client.fetchMeta("https://github.com/u/r")
        assertEquals(42L, meta.ruleVersion)
        assertTrue(meta.ruleAuto)
    }

    @Test
    fun fetchMeta_missingMetaIsVersionZero() = runBlocking {
        val client = RepoClient(FakeFetcher(emptyMap()))
        assertEquals(0L, client.fetchMeta("github.com/u/r").ruleVersion)
    }

    @Test
    fun fetchMeta_badAddressThrows() {
        val client = RepoClient(FakeFetcher(emptyMap()))
        try {
            runBlocking { client.fetchMeta("ftp://example.com/foo") }
            throw AssertionError("应当抛 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("无法识别"))
        }
    }

    @Test
    fun fetchMeta_listUrlDoesNotTouchNetwork() = runBlocking {
        val f = FakeFetcher(emptyMap())
        val client = RepoClient(f)
        assertEquals(0L, client.fetchMeta("https://cdn.example.com/store.json").ruleVersion)
        assertTrue(f.requested.isEmpty())
    }

    // ---------- subscribe（明文） ----------

    @Test
    fun subscribe_plainStoreWithMeta() = runBlocking {
        val json = """
            {"sources":[
              {"id":"a","name":"甲","url":"https://a.example.com",
               "rules":{"searchUrl":"/s?q={{key}}","searchList":".item"}}
            ]}
        """.trimIndent()
        val fetcher = FakeFetcher(
            mapOf(
                "https://raw.githubusercontent.com/u/r/master/meta.json" to """{"ruleVersion":7}""",
                "https://raw.githubusercontent.com/u/r/master/store.json" to json,
            )
        )
        val bundle = RepoClient(fetcher).subscribe("https://github.com/u/r")
        assertEquals(7L, bundle.meta.ruleVersion)
        assertEquals("A", bundle.track)
        assertEquals(1, bundle.sources.size)
        assertEquals("甲", bundle.sources[0].name)
        assertEquals("/s?q={{key}}", bundle.sources[0].rules.searchUrl)
    }

    @Test
    fun subscribe_flatEntriesAreNormalized() = runBlocking {
        val json = """
            [{"bookSourceName":"乙","bookSourceUrl":"https://b.example.com",
              "ruleSearchUrl":"/search?q=searchKey","ruleSearchList":"class.item",
              "ruleBookContent":"img.pic@src"}]
        """.trimIndent()
        val fetcher = FakeFetcher(
            mapOf("https://raw.githubusercontent.com/u/r/master/store.json" to json)
        )
        val bundle = RepoClient(fetcher).subscribe("github.com/u/r")
        val s = bundle.sources.single()
        assertEquals("乙", s.name)
        assertEquals("/search?q=searchKey", s.rules.searchUrl)
        assertEquals("class.item", s.rules.searchList)
        assertEquals("img.pic@src", s.rules.contentUrl)
    }

    // ---------- 明文解析 ----------

    @Test
    fun parsePlainStore_acceptsArraySourcesDataAndSingleObject() {
        val one = """{"id":"x","name":"X","rules":{"searchUrl":"/s"}}"""
        assertEquals(1, RepoClient.parsePlainStore("[$one]")!!.size)
        assertEquals(1, RepoClient.parsePlainStore("""{"sources":[$one]}""")!!.size)
        assertEquals(1, RepoClient.parsePlainStore("""{"data":[$one]}""")!!.size)
        assertEquals(1, RepoClient.parsePlainStore(one)!!.size)
        assertNull(RepoClient.parsePlainStore("not json"))
        assertNull(RepoClient.parsePlainStore("""{"foo":1}"""))
    }
}
