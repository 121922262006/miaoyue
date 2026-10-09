package com.dsh.comic.source

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/rule_evaluator_test.dart`（11 项）。
 */
class RuleEvaluatorTest {

    private val htmlDoc = """
        <html><body>
          <div class="list">
            <div class="item">
              <a class="title" href="/comic/1">海贼王</a>
              <span class="author">尾田荣一郎</span>
              <img class="cover" src="/img/one-piece.jpg"/>
              <p class="intro">热血少年漫</p>
            </div>
            <div class="item">
              <a class="title" href="/comic/2">火影忍者</a>
              <span class="author">岸本齐史</span>
              <img class="cover" src="/img/naruto.jpg"/>
              <p class="intro">忍者题材</p>
            </div>
          </div>
          <div id="main">
            <p>段落一</p><p>段落二</p>
          </div>
        </body></html>
    """.trimIndent()

    private val eval = RuleEvaluator()
    private val doc = Jsoup.parse(htmlDoc)

    private fun rule(s: String): Rule = RuleAnalyzer(s).parse()

    // ---------- CSS / 简写求值 ----------

    @Test
    fun listSelect_thenSubFields() {
        val items = eval.evalNodes(doc, rule(".item"))
        assertEquals(2, items.size)
        assertEquals(listOf("海贼王"), eval.eval(items[0], rule(".title@text")))
        assertEquals(listOf("/comic/1"), eval.eval(items[0], rule("a.title@href")))
        assertEquals(listOf("/img/one-piece.jpg"), eval.eval(items[0], rule("img@src")))
    }

    @Test
    fun multiLevelAtPipeline() {
        assertEquals(listOf("海贼王", "火影忍者"), eval.eval(doc, rule("class.item@class.title@text")))
    }

    @Test
    fun idShorthand() {
        assertEquals(listOf("段落一", "段落二"), eval.eval(doc, rule("id.main@tag.p@text")))
    }

    @Test
    fun orFallback_firstNonEmptyWins() {
        assertEquals(
            listOf("海贼王", "火影忍者"),
            eval.eval(doc, rule(".nope@text || a.title@text"))
        )
    }

    @Test
    fun andMergesResults() {
        assertEquals(
            listOf("尾田荣一郎", "岸本齐史", "热血少年漫", "忍者题材"),
            eval.eval(doc, rule(".author@text && .intro@text"))
        )
    }

    @Test
    fun attrCustom() {
        assertEquals("/comic/1", eval.eval(doc, rule("a.title@attr:href")).first())
    }

    // ---------- XPath 子集求值 ----------

    @Test
    fun xpath_descendantTag_andAttr() {
        assertEquals(
            listOf("/comic/1", "/comic/2"),
            eval.eval(doc, rule("//a[@class=\"title\"]/@href"))
        )
    }

    @Test
    fun xpath_hierarchy_andPredicate() {
        assertEquals(
            listOf("尾田荣一郎", "岸本齐史"),
            eval.eval(doc, rule("//div[@class=\"item\"]/span[@class=\"author\"]/text()"))
        )
    }

    @Test
    fun xpath_containsPredicate() {
        assertEquals(
            listOf("尾田荣一郎", "岸本齐史"),
            eval.eval(doc, rule("//span[contains(@class,\"author\")]/text()"))
        )
    }

    // ---------- JSONPath 子集求值 ----------

    private val json = Json.decode(
        """{"data":{"list":[
             {"name":"A","images":["a1.jpg","a2.jpg"]},
             {"name":"B","images":["b1.jpg"]}
           ]}}"""
    )

    @Test
    fun jsonPath_dotAndIndex() {
        assertEquals(listOf("A"), eval.eval(json, rule("\$.data.list[0].name")))
    }

    @Test
    fun jsonPath_starExpansion() {
        assertEquals(listOf("A", "B"), eval.eval(json, rule("\$.data.list[*].name")))
    }

    @Test
    fun jsonPath_nestedArray() {
        assertEquals(listOf("b1.jpg"), eval.eval(json, rule("\$.data.list[1].images[0]")))
    }

    // ---------- 补充：后处理正则与 json 键备选 ----------

    @Test
    fun postRegex_replacementWithGroups() {
        assertEquals(
            listOf("1", "2"),
            eval.eval(doc, rule("//a[@class=\"title\"]/@href##/comic/(\\d)##\$1"))
        )
    }

    @Test
    fun jsonPath_keyAlternative() {
        val j = Json.decode("""{"season_id":42}""")
        assertEquals(listOf("42"), eval.eval(j, rule("\$.id|\$.season_id")))
    }
}
