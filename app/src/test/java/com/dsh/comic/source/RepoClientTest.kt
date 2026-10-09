package com.dsh.comic.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/comic_source_test.dart` 的「RepoRef 解析」组
 * 与 `engine/test/fetch_meta_test.dart`（4 项），另加本仓库真实样本的
 * 「加密 store 明文分片部分提取」回归。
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
        val r = RepoRef.parse("https://github.com/AcgLibrary/ppcat_store")!!
        assertEquals("github", r.host)
        assertEquals("AcgLibrary", r.user)
        assertEquals("ppcat_store", r.repo)
        assertEquals(
            "https://raw.githubusercontent.com/AcgLibrary/ppcat_store/master/store",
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
        val r = RepoRef.parse("AcgLibrary/ppcat_store")!!
        assertEquals("github.com/AcgLibrary/ppcat_store", r.canonical)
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
    fun subscribe_ppcatFlatEntriesAreNormalized() = runBlocking {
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

    @Test
    fun parseEntriesPrefix_dropsTruncatedTail() {
        val prefix = """[{"id":"a","name":"甲"},{"id":"b","name":"乙"},{"id":"c","na"""
        val out = RepoClient.parseEntriesPrefix(prefix)!!
        assertEquals(2, out.size)
        assertEquals("甲", out[0].name)
        assertEquals("乙", out[1].name)
    }

    // ---------- 真实样本：加密 store 的明文分片 ----------

    private fun fixture(): ByteArray {
        val ins = javaClass.classLoader!!.getResourceAsStream("ppcat_store_sample.bin")
            ?: throw AssertionError("缺少测试样本 ppcat_store_sample.bin")
        return ins.use { it.readBytes() }
    }

    @Test
    fun inspector_readsEncryptedZipStructure() {
        val entry = PpcatStoreInspector.inspect(fixture())!!
        assertEquals(".mh_rules", entry.name)
        assertEquals(8, entry.method) // deflate
        assertTrue(entry.uncompressedSize > entry.compressedSize)
    }

    @Test
    fun partialJson_extractsHundredsOfSources() {
        val text = PpcatStoreInspector.partialJson(fixture())
        assertNotNull("明文分片应当能解出源列表前缀", text)
        assertTrue(text!!.contains("bookSource"))
        val sources = RepoClient.parseEntriesPrefix(text)!!
        // 实测该样本能解出 ~198 条（完整的 deflate 流前缀被留在 EOCD 之后）
        assertTrue("解出 ${sources.size} 条，应 >= 150", sources.size >= 150)
        assertTrue(sources.all { it.id.isNotEmpty() })
        assertTrue(sources.any { it.rules.searchUrl.isNotEmpty() })
    }

    @Test
    fun subscribe_encryptedRepoViaPartialExtraction() = runBlocking {
        val store = fixture()
        val fetcher = FakeFetcher(
            mapOf(
                "https://raw.githubusercontent.com/AcgLibrary/ppcat_store/master/meta" to
                    """{"ruleId":"0","ruleVersion":2009113,"ruleAuto":true}""",
                "https://raw.githubusercontent.com/AcgLibrary/ppcat_store/master/store" to
                    String(store, Charsets.ISO_8859_1),
            )
        )
        val bundle = RepoClient(fetcher).subscribe("github.com/AcgLibrary/ppcat_store")
        assertEquals(2009113L, bundle.meta.ruleVersion)
        assertEquals("B-partial", bundle.track)
        assertTrue("部分提取应拿到 >=150 条，实际 ${bundle.sources.size}", bundle.sources.size >= 150)
        assertFalse(bundle.sources.first().name.isEmpty())
    }
}
