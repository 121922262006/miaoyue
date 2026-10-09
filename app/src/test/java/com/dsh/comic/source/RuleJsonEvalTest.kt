package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 规则求值：**JSON 源**这条路（本地假站就是 JSON 口径）。
 *
 * 为什么补这组用例：写 `tools/fake_comic_site.py` 时踩了一个坑 ——
 * 源里写 `searchList = $.data` + `searchName = name`，假站日志显示 **HTTP 200 拿到了正确 JSON**，
 * 但解析出来 0 条。也就是说问题只可能出在**规则求值**这一层，
 * 而当时项目里**没有任何规则求值的单测**（只能靠真机 + 真站点反复试）。
 *
 * 下面把 JSON 源的标准写法钉住：以后改求值器时，这条链路不用再靠真站验证。
 */
class RuleJsonEvalTest {

    private val payload = """
        {"code":0,"data":[{"name":"第一本","author":"张三","url":"http://x/1"},
                          {"name":"第二本","author":"李四","url":"http://x/2"}]}
    """.trimIndent()

    private fun root() = Json.decode(payload)!!

    private fun nodesOf(rule: String): List<Any?> =
        RuleEvaluator().evalNodes(root(), RuleAnalyzer(rule).parse())

    private fun textsOf(node: Any?, rule: String): List<String> =
        RuleEvaluator().eval(node, RuleAnalyzer(rule).parse())

    @Test
    fun jsonPathListYieldsOneNodePerItem() {
        val nodes = nodesOf("$.data")
        assertEquals("$.data 应当摊平成逐项节点", 2, nodes.size)
        assertTrue("节点应当是 Map（每一条结果）", nodes.all { it is Map<*, *> })
    }

    @Test
    fun fieldRulesReadPropertiesOfEachNode() {
        val nodes = nodesOf("$.data")
        assertEquals(listOf("第一本", "第二本"), textsOf(nodes[0], "name").ifEmpty { emptyList() } + textsOf(nodes[1], "name"))
    }

    @Test
    fun bareFieldNameWorksOnJsonNodes() {
        // ★ 这就是那个 bug：legado 系 JSON 源的写法是 `ruleSearchName = name`（裸字段名）。
        //   裸键走 CSS 时对 Map 只能返回空 → 这类源会**静默搜不到任何结果**。
        val nodes = nodesOf("$.data")
        assertEquals(listOf("第一本"), textsOf(nodes[0], "name"))
        // $. 前缀写法当然也要继续可用（真实源两种写法都有）
        assertEquals(listOf("第一本"), textsOf(nodes[0], "$.name"))
    }

    @Test
    fun bareFieldNameOnJsonListIsEmptyNotCrash() {
        // 列表节点上问一个属性名 → 空结果，而不是抛异常
        assertTrue(textsOf(listOf(mapOf("a" to 1)), "name").isEmpty())
    }

    @Test
    fun cssStillWorksOnHtmlNodes() {
        // 回归保护：HTML 节点上的 CSS 行为不能被这次改动影响
        val doc = org.jsoup.Jsoup.parse("<html><body><div class='item'><span class='name'>甲</span></div></body></html>")
        // 写法用 legado/ppcat 里最常见的裸 CSS（`css:` 前缀不是本引擎的语法）
        for (listRule in listOf(".item", "class.item")) {
            val nodes = RuleEvaluator().evalNodes(doc, RuleAnalyzer(listRule).parse())
            assertEquals("列表规则 `$listRule` 应当匹配到 1 个节点", 1, nodes.size)
            assertEquals(
                "字段规则 `.name@text` 应当取到文本",
                listOf("甲"),
                RuleEvaluator().eval(nodes[0], RuleAnalyzer(".name@text").parse())
            )
        }
    }

    @Test
    fun wrongPathYieldsNothingInsteadOfThrowing() {
        assertTrue("路径不存在要返回空，而不是抛异常（规则写错不该让整个搜索崩）", nodesOf("$.nope").isEmpty())
    }
}
