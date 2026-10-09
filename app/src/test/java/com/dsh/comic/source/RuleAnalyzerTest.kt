package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/rule_analyzer_test.dart`（9 项）。
 */
class RuleAnalyzerTest {

    @Test
    fun cssPipeline_andAttrExtraction() {
        val r = RuleAnalyzer("div.item@tag.a@text").parse()
        assertEquals(1, r.branches.size)
        assertEquals(1, r.branches[0].size) // 单管道
        val pipe = r.branches[0][0]
        assertEquals("css", pipe[0].type)
        assertEquals("div.item", pipe[0].value)
        assertEquals("shorthand", pipe[1].type) // tag.a 是简写
        assertEquals("text", pipe[1].attr)
    }

    @Test
    fun cssPrefix() {
        val r = RuleAnalyzer("@css:.title@text").parse()
        assertEquals("css", r.branches[0][0][0].type)
        assertEquals(".title", r.branches[0][0][0].value)
        assertEquals("text", r.branches[0][0][0].attr)
    }

    @Test
    fun xpathPassthrough() {
        val r = RuleAnalyzer("//div[@class=\"item\"]/a/@href").parse()
        val seg = r.branches[0][0][0]
        assertEquals("xpath", seg.type)
        assertEquals("//div[@class=\"item\"]/a/@href", seg.value)
    }

    @Test
    fun jsonPathPassthrough() {
        val r = RuleAnalyzer("\$.data.list[*].name").parse()
        val seg = r.branches[0][0][0]
        assertEquals("json", seg.type)
        assertEquals("data.list[*].name", seg.value)
    }

    @Test
    fun orAlternatives() {
        val r = RuleAnalyzer(".a@text || .b@text").parse()
        assertEquals(2, r.branches.size)
    }

    @Test
    fun andMergeGroup() {
        val r = RuleAnalyzer(".a@text && .b@text").parse()
        assertEquals(2, r.branches[0].size)
    }

    @Test
    fun separatorsInsideQuotesNotSplit() {
        val r = RuleAnalyzer("a[title=\"x||y\"]@text").parse()
        assertEquals(1, r.branches.size)
    }

    @Test
    fun bareTextAppliesToCurrentNode() {
        val r = RuleAnalyzer("@text").parse()
        val seg = r.branches[0][0][0]
        assertEquals("self", seg.type)
        assertEquals("text", seg.attr)
    }

    @Test
    fun urlTemplateRender() {
        val url = UrlTemplate.render(
            "https://m.example.com/search?q={{key}}&p={{page}}",
            mapOf("key" to "%E6%B5%B7%E8%B4%BC", "page" to "2")
        )
        assertEquals("https://m.example.com/search?q=%E6%B5%B7%E8%B4%BC&p=2", url)
    }

    // ---- URL 模板算术扩展（analyzer 内的 renderUrlTemplate 语义）----

    @Test
    fun urlTemplate_arithmeticOffset() {
        val url = UrlTemplate.render(
            "https://x.com/list?page=searchPage-1",
            mapOf("searchPage" to "3")
        )
        assertEquals("https://x.com/list?page=2", url)
    }

    @Test
    fun urlTemplate_braceArithmetic() {
        val url = UrlTemplate.render(
            "https://x.com/list?page={page+1}",
            mapOf("page" to "1")
        )
        assertEquals("https://x.com/list?page=2", url)
    }

    @Test
    fun urlTemplate_arithmeticExpression() {
        val url = UrlTemplate.render(
            "https://x.com/list?limit={{48*(searchPage-1)}}",
            mapOf("searchPage" to "3")
        )
        assertEquals("https://x.com/list?limit=96", url)
    }

    @Test
    fun arithmetic_eval() {
        assertEquals("96", Arithmetic.eval("48*(3-1)"))
        assertEquals("2", Arithmetic.eval("6/3"))
        assertEquals(null, Arithmetic.eval("abc"))
        assertEquals(null, Arithmetic.eval("1/0"))
    }
}
