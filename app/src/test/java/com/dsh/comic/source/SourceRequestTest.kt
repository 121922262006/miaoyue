package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/request_test.dart`（6 + 5 项）。
 */
class SourceRequestTest {

    // ---------- parseRuleUrl（ppcat @ 语法）----------

    @Test
    fun plainUrl_isGet() {
        val r = SourceRequest.parse("https://m.example.com/search?q=searchKey")
        assertEquals("GET", r.method)
        assertFalse(r.isPost)
        assertEquals("https://m.example.com/search?q=searchKey", r.url)
        assertEquals("", r.body)
    }

    @Test
    fun formBody_isPostForm() {
        val r = SourceRequest.parse("https://m.example.com/api/search@page=searchPage&key=searchKey")
        assertTrue(r.isPost)
        assertEquals("page=searchPage&key=searchKey", r.body)
        assertEquals("application/x-www-form-urlencoded", r.headers["Content-Type"])
    }

    @Test
    fun jsonBody_postJson_bilibiliStyle() {
        val r = SourceRequest.parse(
            "https://manga.bilibili.com/twirp/comic.v1.Comic/Search" +
                    "@{\"platform\":\"h5\",\"key_word\":\"searchKey\",\"page_num\":1}" +
                    "@Header:{\"Content-Type\":\"application/json;charset=UTF-8\"}@PostJson"
        )
        assertTrue(r.isPost)
        assertTrue(r.body.contains("\"key_word\":\"searchKey\""))
        assertTrue(r.headers["Content-Type"]!!.contains("application/json"))
    }

    @Test
    fun headerLenientParsing_unquotedKeys_singleQuotedValues_getPreserved() {
        val r = SourceRequest.parse("/search?title=searchKey&page=searchPage@Header:{Cookie:\"mangabz_lang=2\"}")
        assertEquals("GET", r.method)
        assertEquals("mangabz_lang=2", r.headers["Cookie"])

        val r2 = SourceRequest.parse("/x@Header:{x-requested-with: XMLHttpRequest}")
        assertEquals("XMLHttpRequest", r2.headers["x-requested-with"])
    }

    @Test
    fun atInsideQuotesOrBracesNotSplit_headerValueWithEqualsNotTreatedAsForm() {
        val r = SourceRequest.parse(
            "https://h.example.com/p@{\"sign\":\"a@b\",\"t\":1}" +
                    "@Header:{\"Authorization\":\"Bearer a@b=c\"}@PostJson"
        )
        assertTrue(r.isPost)
        assertEquals("{\"sign\":\"a@b\",\"t\":1}", r.body)
        assertEquals("Bearer a@b=c", r.headers["Authorization"])
    }

    @Test
    fun postJsonMarkerFirst_alsoAccepted() {
        val r = SourceRequest.parse("https://h.example.com/api@PostJson@{\"a\":1}")
        assertTrue(r.isPost)
        assertEquals("{\"a\":1}", r.body)
    }

    // ---------- renderUrlTemplate 数值算术偏移 ----------

    @Test
    fun arithmeticOffset_searchPageMinus1_andPagePlus1() {
        assertEquals(
            "/api?k=x&page=2",
            UrlTemplate.render("/api?k=searchKey&page=searchPage-1", mapOf("key" to "x", "searchPage" to "3"))
        )
        assertEquals(
            "/api?page=5",
            UrlTemplate.render("/api?page={page+1}", mapOf("page" to "4"))
        )
    }

    @Test
    fun nonNumericVariable_notArithmeticallyModified() {
        assertEquals(
            "/api?w=海贼王-1",
            UrlTemplate.render("/api?w=searchKey-1", mapOf("key" to "海贼王"))
        )
    }

    @Test
    fun pageSizeArithmetic() {
        assertEquals(
            "/api?n=20",
            UrlTemplate.render("/api?n=pageSize-10", mapOf("pageSize" to "30"))
        )
    }

    @Test
    fun braceArithmeticExpression_evaluated() {
        assertEquals(
            "/v1/search?q=x&since=0",
            UrlTemplate.render("/v1/search?q=searchKey&since={{48*(searchPage-1)}}", mapOf("key" to "x", "searchPage" to "1"))
        )
        assertEquals(
            "/v1/search?since=96",
            UrlTemplate.render("/v1/search?since={{48*(searchPage-1)}}", mapOf("searchPage" to "3"))
        )
        assertEquals(
            "/api?o=7",
            UrlTemplate.render("/api?o={{searchPage+2}}", mapOf("searchPage" to "5"))
        )
    }

    @Test
    fun arithmeticBoundaries() {
        assertEquals("96", Arithmetic.eval("48*(3-1)"))
        assertEquals("-1", Arithmetic.eval("2-3"))
        assertNull(Arithmetic.eval("10/0"))
        assertNull(Arithmetic.eval("48*("))
        assertNull(Arithmetic.eval("abc"))
    }
}
