package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JSON 路径的 `..`（递归下降）与 `@NoFetch` 修饰符。
 *
 * 依据：拿 484 个真实源做写法统计 ——
 * * `..` 出现在 **43 个源**里（例：`$.data.author..name`、`$..image_list.*`）
 * * `@NoFetch` 出现在 **11 个源**里（例：`url@NoFetch`，语义是"这已经是一个完整地址，不要再拼/请求"）
 *
 * 这类写法错了的后果还是那句：**静默取不到值**（搜得到书、书名是空的；章节地址没了…）。
 */
class RuleJsonDeepTest {

    private fun eval(rule: String, json: String): List<String> =
        RuleEvaluator().eval(Json.decode(json), RuleAnalyzer(rule).parse())

    private fun nodes(rule: String, json: String): List<Any?> =
        RuleEvaluator().evalNodes(Json.decode(json), RuleAnalyzer(rule).parse())

    // ---------- `..` 递归下降 ----------

    @Test
    fun deepFindsNestedField() {
        // 真实形状（CCC追漫台 的 `$.data.author..name`）：作者名字埋在里面好几层
        val json = """{"data":{"author":{"display":{"name":"张三","id":9}}}}"""
        assertEquals(listOf("张三"), eval("$.data.author..name", json))
    }

    @Test
    fun deepPrefersTheShallowestMatch() {
        val json = """{"a":{"name":"浅","b":{"name":"深"}}}"""
        assertEquals("同一层有就直接用它（深度优先，先近后远）", listOf("浅"), eval("$.a..name", json))
    }

    @Test
    fun deepAfterRootWorks() {
        // 动漫之家系的写法：`$..data[*]`
        val json = """{"code":0,"extra":{"data":[{"id":1,"name":"甲"},{"id":2,"name":"乙"}]}}"""
        val n = nodes("$..data[*]", json)
        assertEquals(2, n.size)
        assertEquals(listOf("甲"), RuleEvaluator().eval(n[0], RuleAnalyzer("name").parse()))
    }

    @Test
    fun deepFindOfListYieldsItsItems() {
        // `$..image_list.*` 这类：递归找到数组后逐项展开
        val json = """{"a":{"b":{"image_list":[{"url":"u1"},{"url":"u2"}]}}}"""
        val n = nodes("$..image_list", json)
        assertEquals("递归找到数组后应当摊平成逐项", 2, n.size)
    }

    @Test
    fun deepMissIsEmptyNotCrash() {
        val json = """{"a":{"b":{"c":1}}}"""
        assertTrue(eval("$.a..nope", json).isEmpty())
    }

    @Test
    fun deepOnScalarReturnsEmpty() {
        val json = """{"a":"字符串","b":123}"""
        assertTrue(eval("$.a..x", json).isEmpty())
        assertTrue(eval("$.b..x", json).isEmpty())
    }

    @Test
    fun deepInsideAlternativeBranchesStillWorks() {
        // 真实写法：`$.data.author..name&&$.data.publisher..name`
        val json = """{"data":{"publisher":{"meta":{"name":"某某出版社"}}}}"""
        assertEquals(listOf("某某出版社"), eval("$.data.author..name||$.data.publisher..name", json))
    }

    // ---------- `@NoFetch` ----------

    @Test
    fun noFetchModifierDoesNotEatTheValue() {
        // 真实写法（再漫画）：`url@NoFetch` —— 期望拿到 url 的值，而不是空
        val json = """{"data":{"url":"https://x/c/1","name":"甲"}}"""
        assertEquals(listOf("https://x/c/1"), eval("$.data.url@NoFetch", json))
    }

    @Test
    fun noFetchOnPlainValueKeepsValue() {
        val json = """{"url":"https://y/2"}"""
        assertEquals(listOf("https://y/2"), eval("url@NoFetch", json))
    }
}
