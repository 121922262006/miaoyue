package com.dsh.comic.source

import org.jsoup.Jsoup
import org.junit.Test

/**
 * 规则写法**能力探针**（不是断言，是把各种真实写法跑一遍看结果）。
 *
 * 目的是回答"用户的源里那些写法，引擎到底吃不吃" —— 用 484 个真实源统计出来的高频写法
 * （裸标签@属性 207 处、@css: 26、@NoFetch 18、@json: 16）逐个试。
 * 结果记录在 HANDOFF，后续按影响面补。
 */
class RuleCapabilityProbeTest {

    private val html = """
        <html><body>
          <div class="list">
            <a class="item" href="/b/1" title="第一本"><span class="name">甲</span></a>
            <a class="item" href="/b/2" title="第二本"><span class="name">乙</span></a>
          </div>
          <img class="cover" alt="封面甲" src="/c/1.jpg">
        </body></html>
    """.trimIndent()

    private val json = """{"data":[{"name":"甲","url":"/b/1"}]}"""

    private fun probe(rule: String, root: Any?) {
        val r = runCatching { RuleEvaluator().eval(root, RuleAnalyzer(rule).parse()) }
        val out = r.getOrElse { listOf("✗异常:${it.javaClass.simpleName}") }
        println("PROBE  %-24s -> %s".format(rule, out))
    }

    @Test
    fun probeAllForms() {
        val doc = Jsoup.parse(html)
        val list = RuleEvaluator().evalNodes(doc, RuleAnalyzer("class.list").parse()).firstOrNull() ?: doc
        val jsonRoot = Json.decode(json)

        println("=== HTML 文档 ===")
        probe("class.item", doc)
        probe(".item", doc)
        probe("tag.a", doc)
        probe("a", doc)                      // 裸标签名
        probe("a@title", doc)                // ★ 裸标签 + 属性（语料 207 处）
        probe("img@alt", doc)                // ★ 同上
        probe("@css:.item", doc)             // ★ @css: 前缀（26 处）
        probe("css:.item", doc)
        probe("class.item@title", doc)
        probe("class.item@href", doc)
        probe("class.item@text", doc)
        probe("class.name@text", list)

        println("=== JSON 文档 ===")
        probe("$.data", jsonRoot)
        probe("name", jsonRoot)              // 裸字段名（上一轮已修）
        probe("@json:$.data", jsonRoot)      // ★ @json: 前缀（16 处）
        probe("json:$.data", jsonRoot)
        probe("$.data.*.name", jsonRoot)

        println("=== 修饰符 / 备选 ===")
        probe("title|name", jsonRoot)
        probe("url@NoFetch", jsonRoot)       // ★ NoFetch（18 处）
        probe("$.data.*.url@NoFetch", jsonRoot)
        probe("class.item||class.cover", doc)
        probe("class.item@title##^第", doc)   // 正则后处理
    }
}
