package com.dsh.comic.source

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 2026-10-11 bug 排查的回归钉子。
 *
 * 这几条都是**实测复现过**的缺陷（不是推演），每条都注明改前的错误行为，
 * 免得将来有人重构规则引擎时又把它们放回来。
 */
class RuleEvalRegressionTest {

    private val html = """
        <html><body>
          <div class="wrap">
            <ul>
              <li><a href="/p/1">第一章</a></li>
              <li><a href="/p/2">第二章</a></li>
            </ul>
          </div>
          <div id="main"><p>甲</p></div>
        </body></html>
    """.trimIndent()

    private val ev = RuleEvaluator()
    private val doc = Jsoup.parse(html)

    private fun evalHtml(rule: String): List<String> =
        ev.eval(doc, RuleAnalyzer(rule).parse())

    private fun evalJson(json: String, rule: String): List<String> =
        ev.eval(Json.decode(json), RuleAnalyzer(rule).parse())

    // ================= P0-2：JSON 布尔被 cast 成 Number =================

    /**
     * 改前：`stringify` 里写的是 `is Boolean, is Number -> v as Number`。
     * Kotlin 的**逗号分支不做智能转换**，所以 `v` 还是 `Any?`，
     * `as Number` 是个受检 cast —— 遇到布尔直接抛
     * `ClassCastException: class java.lang.Boolean cannot be cast to class java.lang.Number`。
     * 真实抓包语料里布尔字面量出现 151 处，所以这是可达的线上崩溃。
     */
    @Test
    fun jsonBooleanIsNotCastToNumber() {
        assertEquals(listOf("true"), evalJson("""{"flag": true}""", "$.flag"))
        assertEquals(listOf("false"), evalJson("""{"flag": false}""", "$.flag"))
        // 数字仍然照旧
        assertEquals(listOf("3"), evalJson("""{"n": 3}""", "$.n"))
        assertEquals(listOf("3.5"), evalJson("""{"n": 3.5}""", "$.n"))
    }

    /** 同一个坑在 `||` 备选分支上也会踩到（布尔命中就走 stringify）。 */
    @Test
    fun jsonBooleanInFallbackBranchDoesNotThrow() {
        assertEquals(listOf("true"), evalJson("""{"a": true, "b": "x"}""", "$.a||$.b"))
    }

    // ================= 潜伏-1：`./` / `.//` 前缀让整条 XPath 取空 =================

    /**
     * 改前实测（见 2026-10-11 排查）：
     *  - `@XPath:.//a/@href`    → `[]`（应为 1 条）
     *  - `@XPath:./div/ul/li`   → `[]`（应为 2 条）
     *  - `@XPath:/body//a/@href`→ `[]`（应为 2 条）
     * 原因：`./` 被消费掉后紧接着的 `/` 让 `xpathSteps` 产出一个**空 tag** 的步骤，
     * 而空 tag 按「找一个标签名叫空的元素」去 `children()` 过滤 → 恒不命中。
     * 另外第一步的绝对定位用 `children()` 逐级比名，Document 的 children 只有 `html`，
     * 所以 `/body` 这类从根出发的路径也恒空。
     */
    @Test
    fun relativeDotPrefixedXPathResolves() {
        assertEquals(listOf("第一章", "第二章"), evalHtml("@XPath:./div/ul/li"))
        assertEquals(listOf("第一章", "第二章"), evalHtml("@XPath:./div/ul/li/text()"))
    }

    @Test
    fun bodyPrefixedAbsoluteXPathResolves() {
        assertEquals(listOf("/p/1", "/p/2"), evalHtml("@XPath:/body//a/@href"))
        assertEquals(listOf("/p/1", "/p/2"), evalHtml("@XPath:/html/body//a/@href"))
    }

    /** `//`（descendant）这条路本来就是好的，钉住别回退。 */
    @Test
    fun descendantXPathStillWorks() {
        assertEquals(listOf("/p/1", "/p/2"), evalHtml("@XPath://a/@href"))
        assertEquals(listOf("/p/1", "/p/2"), evalHtml("@XPath://div/ul//a/@href"))
        assertEquals(listOf("第一章", "第二章"), evalHtml("@XPath://li/a/text()"))
    }

    // ================= 潜伏-2：`@XPath:` 前缀吞掉 `##` 后处理 =================

    /**
     * 改前：`RuleAnalyzer` 里 `@XPath:` 分支直接
     * `return listOf(Seg(type = "xpath", value = rest.substring(7)))` ——
     * **没带 `regex` / `replacement`**，于是 `##` 清洗被静默丢弃。
     * 对照：裸 XPath 分支与 json 分支都带了后处理，只有这个显式前缀漏了。
     * 实测改前 `@XPath://li/a/@href##/\d+##N` → `[/p/1, /p/2]`（未替换）。
     */
    @Test
    fun xPathPrefixKeepsPostRegex() {
        assertEquals(listOf("N", "N"), evalHtml("@XPath://li/a/@href##/[0-9]+##N"))
    }

    /** 不带 `##` 时行为不变。 */
    @Test
    fun xPathPrefixWithoutPostRegexUnchanged() {
        assertEquals(listOf("/p/1", "/p/2"), evalHtml("@XPath://li/a/@href"))
    }

    // ================= 防御：畸形 XPath 不能死循环 =================

    /**
     * 解析器吃的是用户/社区的任意字符串。改前 `xpathSteps` 的 while 循环
     * 在某些畸形输入（下标不推进）上会**死转**。钳住这个性质。
     */
    @Test(timeout = 5_000)
    fun malformedXPathTerminatesQuickly() {
        // 只要能返回（不超时、不抛）就算过；不关心取到什么
        evalHtml("@XPath:a[")
        evalHtml("@XPath:[[[")
        evalHtml("@XPath:/")
        evalHtml("@XPath:.")
        evalHtml("@XPath:./")
        evalHtml("@XPath://")
        evalHtml("@XPath:...")
        assertTrue(true)
    }
}
