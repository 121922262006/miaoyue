package com.dsh.comic.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/chapter_url_mapping_test.dart`。
 *
 * 关键语义：ppcat 双字段源里
 * - `ruleContentUrl` = **章节链接**规则 → `rules.chapterUrl`
 * - `ruleChapterUrl` = **展开目录**入口，仅在 chapterUrl 为空时回填
 * - `ruleBookContent` = 取图规则 → `rules.contentUrl`
 *
 * 未移植：依赖 `../app/assets/store.json` 腾讯快照的那条（我们不分发源快照）；
 * Dart 版用 `MockClient` 的那条改为用 [SourceRuntimeTest.FakeFetcher] 等价覆盖。
 */
class ChapterUrlMappingTest {

    private fun fakeFetcher(routes: Map<String, String>): Fetcher =
        object : Fetcher {
            override suspend fun getString(url: String, headers: Map<String, String>?, charset: String?): String =
                routes[url] ?: throw FetchException("no route for $url")

            override suspend fun getBytes(url: String, headers: Map<String, String>?): ByteArray =
                getString(url, headers, null).toByteArray(Charsets.UTF_8)

            override suspend fun send(request: SourceRequest, headers: Map<String, String>?): ByteArray =
                getString(request.url, headers, null).toByteArray(Charsets.UTF_8)
        }

    @Test
    fun dualFields_preferRuleContentUrl_orderIndependent() {
        val fields = listOf(
            "ruleContentUrl" to "tag.a@href",
            "ruleChapterUrl" to "id.btn_expandChapterList@href",
            "ruleBookContent" to "img.pic@src",
        )
        for (entries in listOf(fields, fields.reversed())) {
            val j = linkedMapOf<String, Any?>().apply { entries.forEach { (k, v) -> put(k, v) } }
            for (source in listOf(ComicSource.fromPpcatFlat(j), ComicSource.fromJson(j))) {
                assertEquals("tag.a@href", source.rules.chapterUrl)
                assertEquals("img.pic@src", source.rules.contentUrl)
            }
        }
    }

    @Test
    fun fallbackToRuleChapterUrl_whenContentUrlMissingEmptyOrWrongType() {
        val variants = listOf(
            emptyMap(),
            mapOf("ruleContentUrl" to ""),
            mapOf("ruleContentUrl" to null),
            mapOf("ruleContentUrl" to 42),
        )
        for (extra in variants) {
            val j = linkedMapOf<String, Any?>()
            j.putAll(extra)
            j["ruleChapterUrl"] = "tag.a@href"
            for (source in listOf(ComicSource.fromPpcatFlat(j), ComicSource.fromJson(j))) {
                assertEquals("$extra", "tag.a@href", source.rules.chapterUrl)
            }
        }
    }

    @Test
    fun noValidChapterRule_staysEmpty() {
        val variants = listOf(
            emptyMap(),
            mapOf("ruleContentUrl" to "", "ruleChapterUrl" to ""),
            mapOf("ruleContentUrl" to null, "ruleChapterUrl" to null),
            mapOf("ruleContentUrl" to 42, "ruleChapterUrl" to 42),
        )
        for (fields in variants) {
            val j = linkedMapOf<String, Any?>()
            j.putAll(fields)
            assertTrue("$fields", ComicSource.fromPpcatFlat(j).rules.chapterUrl.isEmpty())
            assertTrue("$fields", ComicSource.fromJson(j).rules.chapterUrl.isEmpty())
        }
    }

    @Test
    fun fromJson_fallbackDoesNotOverrideNestedChapterUrl() {
        val source = ComicSource.fromJson(
            mapOf(
                "rules" to mapOf("chapterUrl" to "a.saved@href"),
                "ruleContentUrl" to "",
                "ruleChapterUrl" to "id.btn_expandChapterList@href",
            )
        )
        assertEquals("a.saved@href", source.rules.chapterUrl)

        val empty = ComicSource.fromJson(
            mapOf(
                "rules" to mapOf("chapterUrl" to ""),
                "ruleChapterUrl" to "tag.a@href",
            )
        )
        assertEquals("tag.a@href", empty.rules.chapterUrl)
    }

    @Test
    fun dualFieldSource_loadsCatalogAndImages() = runBlocking {
        val fetcher = fakeFetcher(
            mapOf(
                "https://comic.example/comic/1" to """
                    <a id="btn_expandChapterList" href="/comic/1/catalog">展开目录</a>
                    <ul class="chapters">
                      <li><a href="/chapter/1">第1话</a></li>
                      <li><a href="/chapter/2">第2话</a></li>
                    </ul>
                """.trimIndent(),
                "https://comic.example/chapter/1" to """<img class="pic" src="/images/1.jpg">""",
            )
        )
        val source = ComicSource.fromPpcatFlat(
            mapOf(
                "bookSourceName" to "双字段测试源",
                "bookSourceUrl" to "https://comic.example",
                "ruleChapterList" to ".chapters li",
                "ruleChapterName" to "tag.a@text",
                "ruleContentUrl" to "tag.a@href",
                "ruleChapterUrl" to "id.btn_expandChapterList@href",
                "ruleBookContent" to "img.pic@src",
            )
        )
        val rt = SourceRuntime(source, fetcher)
        val (_, chapters) = rt.detail("https://comic.example/comic/1")
        assertEquals(listOf("第1话", "第2话"), chapters.map { it.title })
        assertEquals(
            listOf("https://comic.example/chapter/1", "https://comic.example/chapter/2"),
            chapters.map { it.url },
        )
        assertEquals(
            listOf("https://comic.example/images/1.jpg"),
            rt.images(chapters.first().url),
        )
    }
}
