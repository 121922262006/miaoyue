package com.dsh.comic.source

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/source_runtime_test.dart`（运行时全链路验收）。
 *
 * 覆盖：搜索/详情/章节/取图全链路、相对链接绝对化、JSON API 型源、
 * ppcat `@` 语法（POST form / PostJson + 算术页码）、`{$.id}` 字面模板、
 * `{{js}}` 列表块、JS 取图钩子回退、章节列表翻页去重。
 */
class SourceRuntimeTest {

    /** 内存 Fake：URL → 文本（与 Dart FakeFetcher 等价）。 */
    private class FakeFetcher(private val routes: Map<String, String>) : Fetcher {
        val requested = mutableListOf<String>()
        val sentRequests = mutableListOf<SourceRequest>()

        private fun hit(url: String): String =
            routes[url] ?: routes[url.split("?").first()]
            ?: throw FetchException("no route for $url")

        override suspend fun getString(url: String, headers: Map<String, String>?, charset: String?): String {
            requested.add(url)
            return hit(url)
        }

        override suspend fun getBytes(url: String, headers: Map<String, String>?): ByteArray =
            getString(url, headers, null).toByteArray(Charsets.UTF_8)

        override suspend fun send(request: SourceRequest, headers: Map<String, String>?): ByteArray {
            sentRequests.add(request)
            return getString(request.url, headers, null).toByteArray(Charsets.UTF_8)
        }
    }

    private val searchPage = """
        <html><body><div class="list">
          <div class="item">
            <a class="title" href="/comic/1">海贼王</a>
            <span class="author">尾田</span>
            <img class="cover" src="/img/op.jpg"/>
          </div>
          <div class="item">
            <a class="title" href="/comic/2">火影</a>
            <span class="author">岸本</span>
            <img class="cover" src="/img/nr.jpg"/>
          </div>
        </div>
        <a class="next" href="/search?page=2">下一页</a>
        </body></html>
    """.trimIndent()

    private val detailPage = """
        <html><body>
          <h1 class="name">海贼王</h1>
          <span class="author">尾田荣一郎</span>
          <img class="cover" src="https://img.example.com/op.jpg"/>
          <p class="intro">要成为海贼王的男人</p>
          <div class="chapters">
            <a class="ch" href="/comic/1/1">第1话</a>
            <a class="ch" href="/comic/1/2">第2话</a>
          </div>
        </body></html>
    """.trimIndent()

    private val chapterPage = """
        <html><body><div class="pics">
          <img class="pic" src="https://img.example.com/p1.jpg"/>
          <img class="pic" src="https://img.example.com/p2.jpg"/>
          <a class="next-page" href="?part=2">下一页</a>
        </div></body></html>
    """.trimIndent()

    private val chapterPage2 = """
        <html><body><div class="pics">
          <img class="pic" src="https://img.example.com/p3.jpg"/>
        </div></body></html>
    """.trimIndent()

    private fun buildSource(): ComicSource = ComicSource.fromJson(
        mapOf(
            "id" to "test",
            "name" to "测试源",
            "url" to "https://m.example.com",
            "rules" to mapOf(
                "searchUrl" to "https://m.example.com/search?q={{key}}&page={{page}}",
                "searchList" to ".item",
                "searchName" to ".title@text",
                "searchAuthor" to ".author@text",
                "searchCoverUrl" to "img@src",
                "searchBookUrl" to "a.title@href",
                "searchUrlNext" to ".next@href",
                "bookName" to ".name@text",
                "bookAuthor" to ".author@text",
                "bookCoverUrl" to ".cover@src",
                "bookIntroduce" to ".intro@text",
                "chapterList" to ".chapters a",
                "chapterName" to "@text",
                "chapterUrl" to "@href",
                "contentUrl" to "img.pic@src",
                "contentUrlNext" to ".next-page@href",
            ),
        )
    )

    // ---------- 全链路 ----------

    @Test
    fun search_listAndRelativeLinksAbsolute() = runBlocking {
        val fetcher = FakeFetcher(
            mapOf(
                "https://m.example.com/search?q=%E6%B5%B7%E8%B4%BC&page=1" to searchPage,
                "https://m.example.com/comic/1" to detailPage,
                "https://m.example.com/comic/1/1" to chapterPage,
                "https://m.example.com/comic/1/1?part=2" to chapterPage2,
            )
        )
        val rt = SourceRuntime(buildSource(), fetcher)
        val page = rt.search("海贼", page = 1)
        assertEquals(2, page.items.size)
        assertEquals("海贼王", page.items.first().name)
        assertEquals("尾田", page.items.first().author)
        assertEquals("https://m.example.com/img/op.jpg", page.items.first().coverUrl)
        assertEquals("https://m.example.com/comic/1", page.items.first().bookUrl)
        assertEquals("https://m.example.com/search?page=2", page.nextPage)
    }

    @Test
    fun detail_bookAndChapters() = runBlocking {
        val fetcher = FakeFetcher(mapOf("https://m.example.com/comic/1" to detailPage))
        val rt = SourceRuntime(buildSource(), fetcher)
        val (book, chapters) = rt.detail("https://m.example.com/comic/1")
        assertEquals("海贼王", book.name)
        assertEquals("要成为海贼王的男人", book.introduce)
        assertEquals(2, chapters.size)
        assertEquals("第1话", chapters.first().title)
        assertEquals("https://m.example.com/comic/1/1", chapters.first().url)
    }

    @Test
    fun images_followUrlNext() = runBlocking {
        val fetcher = FakeFetcher(
            mapOf(
                "https://m.example.com/comic/1/1" to chapterPage,
                "https://m.example.com/comic/1/1?part=2" to chapterPage2,
            )
        )
        val rt = SourceRuntime(buildSource(), fetcher)
        val imgs = rt.images("https://m.example.com/comic/1/1")
        assertEquals(
            listOf(
                "https://img.example.com/p1.jpg",
                "https://img.example.com/p2.jpg",
                "https://img.example.com/p3.jpg",
            ),
            imgs,
        )
        assertEquals(1, fetcher.requested.count { it.contains("part=2") })
    }

    @Test
    fun chapterListPaging_pagesAndDedupes() = runBlocking {
        val detailP1 = """
            <html><body><h1 class="name">翻页书</h1>
            <div class="chapters"><a class="ch" href="/c/1">第1话</a><a class="ch" href="/c/2">第2话</a></div>
            <a class="next" href="/book/1?p=2">下一页</a></body></html>
        """.trimIndent()
        val detailP2 = """
            <html><body><div class="chapters"><a class="ch" href="/c/3">第3话</a></div>
            </body></html>
        """.trimIndent()
        val fetcher = FakeFetcher(
            mapOf(
                "https://m.example.com/book/1" to detailP1,
                "https://m.example.com/book/1?p=2" to detailP2,
            )
        )
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "pg",
                "name" to "翻页源",
                "url" to "https://m.example.com",
                "rules" to mapOf(
                    "bookName" to ".name@text",
                    "chapterList" to ".chapters a",
                    "chapterName" to "@text",
                    "chapterUrl" to "@href",
                    "chapterUrlNext" to "a.next@href",
                ),
            )
        )
        val rt = SourceRuntime(src, fetcher)
        val (book, chapters) = rt.detail("https://m.example.com/book/1")
        assertEquals("翻页书", book.name)
        assertEquals(listOf("第1话", "第2话", "第3话"), chapters.map { it.title })
        assertEquals("https://m.example.com/c/3", chapters.last().url)
    }

    // ---------- JSON API 型源 ----------

    @Test
    fun jsonApiSource_jsonPathRules() = runBlocking {
        val body = JSONObject()
            .put(
                "data",
                JSONObject().put(
                    "list",
                    JSONArray()
                        .put(JSONObject().put("title", "甲").put("url", "/book/1").put("cover", "https://img.example.com/1.jpg"))
                        .put(JSONObject().put("title", "乙").put("url", "/book/2").put("cover", "https://img.example.com/2.jpg"))
                )
            )
            .toString()
        val fetcher = FakeFetcher(mapOf("https://api.example.com/search?q=a" to body))
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "api",
                "name" to "API源",
                "rules" to mapOf(
                    "searchUrl" to "https://api.example.com/search?q={{key}}",
                    "searchList" to "$.data.list[*]",
                    "searchName" to "$.title",
                    "searchBookUrl" to "$.url",
                    "searchCoverUrl" to "$.cover",
                ),
            )
        )
        val rt = SourceRuntime(src, fetcher)
        val page = rt.search("a")
        assertEquals(2, page.items.size)
        assertEquals("甲", page.items.first().name)
        assertEquals("https://img.example.com/1.jpg", page.items.first().coverUrl)
    }

    // ---------- ppcat @ 语法 ----------

    @Test
    fun postForm_sendsMethodBodyAndHeaders() = runBlocking {
        val body = JSONObject()
            .put("list", JSONArray().put(JSONObject().put("title", "丙").put("url", "/book/9")))
            .toString()
        val fetcher = FakeFetcher(mapOf("https://api.example.com/search" to body))
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "post",
                "name" to "POST源",
                "url" to "https://api.example.com",
                "rules" to mapOf(
                    "searchUrl" to "/search@page={{page}}&key={{key}}",
                    "searchList" to "$.list[*]",
                    "searchName" to "$.title",
                    "searchBookUrl" to "$.url",
                ),
            )
        )
        val rt = SourceRuntime(src, fetcher)
        val page = rt.search("海贼")
        assertEquals("丙", page.items.single().name)
        val req = fetcher.sentRequests.single()
        assertTrue(req.isPost)
        assertEquals("page=1&key=%E6%B5%B7%E8%B4%BC", req.body)
        assertEquals("application/x-www-form-urlencoded", req.headers["Content-Type"])
        assertTrue(req.headers["User-Agent"]!!.isNotEmpty())
    }

    @Test
    fun postJson_arithmeticPageNumber() = runBlocking {
        val fetcher = FakeFetcher(mapOf("https://api.example.com/twirp/Search" to """{"list":[]}"""))
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "pj",
                "name" to "PostJson源",
                "url" to "https://api.example.com",
                "rules" to mapOf(
                    "searchUrl" to """/twirp/Search@{"page_num":searchPage-1}@PostJson""",
                    "searchList" to "$.list[*]",
                ),
            )
        )
        val rt = SourceRuntime(src, fetcher)
        rt.search("x", page = 2)
        val req = fetcher.sentRequests.single()
        assertTrue(req.isPost)
        assertEquals("""{"page_num":1}""", req.body)
        assertTrue(req.headers["Content-Type"]!!.contains("application/json"))
    }

    // ---------- 快看式：数组摊平 + {$.id} 模板 ----------

    @Test
    fun kkmhStyle_arrayFlattenAndLiteralTemplate() = runBlocking {
        val body = JSONObject()
            .put("code", 200)
            .put(
                "data",
                JSONObject().put(
                    "hit",
                    JSONArray()
                        .put(JSONObject().put("id", 3095).put("title", "斗罗大陆外传"))
                        .put(JSONObject().put("id", 4096).put("title", "斗罗大陆"))
                )
            )
            .toString()
        val fetcher = FakeFetcher(
            mapOf(
                "https://www.kkmh.example.com/v1/search/topic?q=%E6%96%97%E7%BD%97&since=0&count=48" to body
            )
        )
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "kkmh",
                "name" to "快看式源",
                "url" to "https://www.kkmh.example.com",
                "rules" to mapOf(
                    "searchUrl" to "/v1/search/topic?q={{key}}&since={{48*(searchPage-1)}}&count=48",
                    "searchList" to "$.data.hit||$.data.topics",
                    "searchName" to "$.title",
                    "searchBookUrl" to "https://www.kkmh.example.com/web/topic/{$.id}/",
                ),
            )
        )
        val rt = SourceRuntime(src, fetcher)
        val page = rt.search("斗罗")
        assertEquals(2, page.items.size)
        assertEquals("斗罗大陆外传", page.items.first().name)
        assertEquals("https://www.kkmh.example.com/web/topic/3095/", page.items.first().bookUrl)
        assertEquals("https://www.kkmh.example.com/web/topic/4096/", page.items.last().bookUrl)
    }

    // ---------- JS 取图钩子 ----------

    @Test
    fun jsHook_fallbackAndNewlineSplit() = runBlocking {
        val fetcher = FakeFetcher(
            mapOf(
                "https://m.example.com/c/1" to "<html><body>div内容，无 img 规则命中</body></html>",
                "https://m.example.com/c/2" to "<html><body>page2</body></html>",
            )
        )
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "jsimg",
                "name" to "JS取图源",
                "url" to "https://m.example.com",
                "rules" to mapOf(
                    "contentUrl" to "\$function getImgList(html) {\n" +
                        "  return ['https://img.example.com/p1.jpg', '/img/p2.jpg'];\n" +
                        "}\ngetImgList(html)"
                ),
            )
        )
        val calls = mutableListOf<Map<String, String>>()
        val hook: JsHook = { _, env ->
            calls.add(env)
            "https://img.example.com/p1.jpg\n/img/p2.jpg"
        }
        val rt = SourceRuntime(src, fetcher, hook)
        val imgs = rt.images("https://m.example.com/c/1")
        assertEquals(
            listOf("https://img.example.com/p1.jpg", "https://m.example.com/img/p2.jpg"),
            imgs,
        )
        assertEquals(1, calls.size)
        assertTrue(calls.single()["html"]!!.contains("div内容"))
        assertEquals("https://m.example.com/c/1", calls.single()["baseUrl"])
    }

    @Test
    fun jsHook_jsonArrayResult() = runBlocking {
        val fetcher = FakeFetcher(mapOf("https://m.example.com/c/9" to "<html>x</html>"))
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "jsjson",
                "name" to "JS JSON源",
                "url" to "https://m.example.com",
                "rules" to mapOf("contentUrl" to "\$function getImgList(html){return []}"),
            )
        )
        val hook: JsHook = { _, _ ->
            JSONArray().put(JSONObject().put("url", "https://img.example.com/a.jpg")).toString()
        }
        val rt = SourceRuntime(src, fetcher, hook)
        assertEquals(listOf("https://img.example.com/a.jpg"), rt.images("https://m.example.com/c/9"))
    }

    @Test
    fun jsonPathRuleDoesNotTriggerJsHook_andMissingHookIsSilent() = runBlocking {
        val fetcher = FakeFetcher(mapOf("https://m.example.com/c/3" to """{"pics":["/a.jpg"]}"""))
        var hookCalled = false
        val src1 = ComicSource.fromJson(
            mapOf(
                "id" to "jp",
                "url" to "https://m.example.com",
                "rules" to mapOf("contentUrl" to "$.pics[*]"),
            )
        )
        val rt1 = SourceRuntime(src1, fetcher) { _, _ ->
            hookCalled = true
            null
        }
        assertEquals(listOf("https://m.example.com/a.jpg"), rt1.images("https://m.example.com/c/3"))
        assertFalse(hookCalled)

        val src2 = ComicSource.fromJson(
            mapOf(
                "id" to "js2",
                "url" to "https://m.example.com",
                "rules" to mapOf("contentUrl" to "\$function getImgList(html){}"),
            )
        )
        val rt2 = SourceRuntime(src2, fetcher)
        assertTrue(rt2.images("https://m.example.com/c/3").isEmpty())
    }
}
