package com.dsh.comic

import com.dsh.comic.source.ComicSource
import com.dsh.comic.source.Fetcher
import com.dsh.comic.source.FetchException
import com.dsh.comic.source.JsRuntime
import com.dsh.comic.source.SourceRequest
import com.dsh.comic.source.SourceRuntime
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 规则 JS 引擎（Rhino）验收。
 *
 * 背景：皮皮喵源快照 493 条里 **261 条**的取图规则是 JS 形态
 * （`getImgList` 89 / `html.match` 85 / `JSON.parse` 57 / `@js:` 131 / `$` 100），
 * 没引擎这些源一张图都抓不到。
 */
class RhinoJsTest {

    private val html = """
        <html><body>
          <div id="pics">
            <img src="https://img.example.com/a1.jpg">
            <img src="https://img.example.com/a2.jpg">
          </div>
          <script>var next="https://img.example.com/p2.html"</script>
        </body></html>
    """.trimIndent()

    @Before
    fun setUp() {
        RhinoJs.timeoutMs = 10_000
        RhinoJs.install()
    }

    @After
    fun tearDown() {
        JsRuntime.install(null)
        RhinoJs.timeoutMs = 10_000
    }

    // ---------- 基本契约 ----------

    @Test
    fun envVarsAreVisible() {
        assertEquals("hello", RhinoJs.eval("result", mapOf("result" to "hello")))
        assertEquals("page text", RhinoJs.eval("html", mapOf("html" to "page text")))
    }

    @Test
    fun stringConcatAndRegexReplace() {
        // ppcat 里最常见的两种 @js: 写法
        assertEquals(
            "https://x.com/1",
            RhinoJs.eval("""'https://x.com/'+result""", mapOf("result" to "1"))
        )
        assertEquals(
            "https://x.com/a.jpg",
            RhinoJs.eval(
                """result.replace(/http:/gi,"https:")""",
                mapOf("result" to "http://x.com/a.jpg")
            )
        )
        // 去掉反斜杠（ppcat 源里 `http:\/\/…` 转义写法）
        assertEquals(
            "https://x.com/a.jpg",
            RhinoJs.eval("""result.replace(/\\/g,"")""", mapOf("result" to "https:\\/\\/x.com/a.jpg"))
        )
    }

    @Test
    fun htmlMatchExtraction() {
        val out = RhinoJs.eval(
            """html.match(/https:\/\/img\.example\.com\/[^"]+\.jpg/g).join("\n")""",
            mapOf("html" to html)
        )
        assertEquals("https://img.example.com/a1.jpg\nhttps://img.example.com/a2.jpg", out)
    }

    @Test
    fun jsonParseOfResult() {
        val out = RhinoJs.eval(
            """var j=JSON.parse(result); j.data.list.map(function(x){return x.url}).join("|")""",
            mapOf("result" to """{"data":{"list":[{"url":"/b/1"},{"url":"/b/2"}]}}""")
        )
        assertEquals("/b/1|/b/2", out)
    }

    @Test
    fun arrayResultBecomesJson() {
        val out = RhinoJs.eval("""['https://a/1.jpg','https://a/2.jpg']""", emptyMap())
        assertEquals("""["https://a/1.jpg","https://a/2.jpg"]""", out)
    }

    @Test
    fun undefinedAndEmptyReturnNull() {
        assertNull(RhinoJs.eval("undefined", emptyMap()))
        assertNull(RhinoJs.eval("null", emptyMap()))
        assertNull(RhinoJs.eval("[]", emptyMap()))
        assertNull(RhinoJs.eval("", emptyMap()))
    }

    // ---------- ppcat 契约：getImgList ----------

    @Test
    fun getImgListDefinitionAndSelfCall() {
        // 内容规则里函数定义 + 末尾自调用（引擎侧 evalJsImages 也会补调用）
        val code = """
            function getImgList(html){
              var list = html.match(/https:\/\/img\.example\.com\/[^"]+/g);
              return list;
            }
            getImgList(html)
        """.trimIndent()
        val out = RhinoJs.eval(code, mapOf("html" to html))
        assertTrue(out!!.contains("a1.jpg"))
        assertTrue(out.contains("a2.jpg"))
    }

    // ---------- 沙箱 ----------

    @Test
    fun javaClassesAreBlocked() {
        assertNull(RhinoJs.eval("""java.lang.Runtime.getRuntime().exec("calc")""", emptyMap()))
        assertNull(RhinoJs.eval("""Packages.java.io.File""", emptyMap()))
        assertNull(RhinoJs.eval("""JavaAdapter""", emptyMap()))
        assertNull(RhinoJs.eval("""this.getClass()""", emptyMap()))
        assertNull(RhinoJs.eval("""importPackage(java.io)""", emptyMap()))
    }

    @Test
    fun javaBridgeShape() {
        assertEquals("function", RhinoJs.eval("typeof java.ajax", emptyMap()))
        assertEquals("object", RhinoJs.eval("typeof java.fns", emptyMap()))
        assertEquals("null", RhinoJs.eval("String(java.getHostObj('JSZip'))", emptyMap()))
    }

    @Test
    fun infiniteLoopIsInterruptedByWatchdog() {
        RhinoJs.timeoutMs = 300
        val t0 = System.currentTimeMillis()
        val out = RhinoJs.eval("while(true){}", emptyMap())
        val dt = System.currentTimeMillis() - t0
        assertNull(out)
        assertTrue("看门狗应在 1s 内中断，实际 ${dt}ms", dt < 3000)
    }

    @Test
    fun syntaxErrorReturnsNull() {
        assertNull(RhinoJs.eval("function (", emptyMap()))
    }

    // ---------- 与引擎串起来（SourceRuntime 的 JS 取图回退）----------

    private class FakeFetcher(private val routes: Map<String, String>) : Fetcher {
        val requested = mutableListOf<String>()
        override suspend fun getString(url: String, headers: Map<String, String>?, charset: String?): String {
            requested.add(url)
            return routes[url] ?: throw FetchException("no route for $url")
        }

        override suspend fun getBytes(url: String, headers: Map<String, String>?): ByteArray =
            getString(url, headers, null).toByteArray(Charsets.UTF_8)

        override suspend fun send(request: SourceRequest, headers: Map<String, String>?): ByteArray =
            getString(request.url, headers, null).toByteArray(Charsets.UTF_8)
    }

    @Test
    fun sourceRuntime_jsContentRule_fetchesImages() = runBlocking {
        val page = """
            <html><body><div class="pics">
              <img class="pic" src="https://img.example.com/a1.jpg"/>
            </div></body></html>
        """.trimIndent()
        val fetcher = FakeFetcher(mapOf("https://m.example.com/c/1" to page))
        val src = ComicSource.fromJson(
            mapOf(
                "id" to "js",
                "name" to "JS源",
                "url" to "https://m.example.com",
                "rules" to mapOf(
                    // 取图规则是 JS：CSS 求值必然为空 → 走 JS 钩子
                    "contentUrl" to "\$function getImgList(html){\n" +
                        "  return html.match(/https:\\/\\/img\\.example\\.com\\/[^\"]+/g);\n" +
                        "}\ngetImgList(html)"
                ),
            )
        )
        val rt = SourceRuntime(src, fetcher) { code, env ->
            RhinoJs.eval(code, env)
        }
        val imgs = rt.images("https://m.example.com/c/1")
        assertEquals(listOf("https://img.example.com/a1.jpg"), imgs)
    }

    @Test
    fun jsLiteFallsBackToRealEngine() {
        // 静态子集求不出来的写法（正则 + JSON.parse）应落到 Rhino
        val code = """var out = html.match(/a(\d+)/)[1]; out"""
        val viaLite = com.dsh.comic.source.JsLite.eval(code, "xxa42yy")
        assertEquals("42", viaLite)

        // 卸掉引擎后回到原语义：null
        JsRuntime.install(null)
        assertNull(com.dsh.comic.source.JsLite.eval(code, "xxa42yy"))
    }

    @Test
    fun jsRuntimeWithoutEngineIsFailSoft() {
        JsRuntime.install(null)
        assertFalse(JsRuntime.available)
        assertNull(JsRuntime.eval("1+1", emptyMap()))
    }
}
