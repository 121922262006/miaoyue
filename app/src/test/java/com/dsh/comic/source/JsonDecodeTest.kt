package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
/**
 * `Json.decode` / `Json.decodeMap` 的**类型不变量**测试，外加 `Json.encode` 的数值与转义边界。
 *
 * ★ 为什么需要：
 *   全仓库有若干处「JSON 文本 → Kotlin Map」的转换，它们依赖一条隐含约定：
 *   **`decode` 对 JSON object 一定返回 `LinkedHashMap<String, Any?>`**（而不是
 *   `JSONObject`）。这条约定一旦被破坏，`as? Map<...>` 会静默返回 null，
 *   而调用方（如 `Backup.sourceFrom`）会**把整个源当成解析失败丢掉**——
 *   正是"恢复后源还在、却一个都搜不出东西"那类静默数据丢失。
 *
 *   2026-10-11 把这条约定收敛到 `decodeMap` 一个入口（顺便消掉调用点上的
 *   `Unchecked cast` 警告），这里用测试把它钉住。
 */
class JsonDecodeTest {

    @Test
    fun decodeMapReturnsLinkedHashMapForObject() {
        val m = Json.decodeMap("""{"a":1,"b":"x"}""")
        assertNotNull("JSON object 必须能解成 Map", m)
        assertEquals(2, m!!.size)
        assertEquals(1, m["a"])
        assertEquals("x", m["b"])
        // 「是 Map 而非 JSONObject」由**类型系统**保证（`decodeMap` 的返回类型就是
        // `Map<String, Any?>?`），所以这里不再写 `m is Map<*, *>` ——
        // 那在编译期恒真，是条无效断言（编译器也会报 "always true"）。
        // 真正要防的是"嵌套结构没被还原成 Map"，那由下面 `decodeMapNestsMapsAndLists` 覆盖。
    }

    /**
     * ⚠ **不要断言键序**：`org.json` 的 `JSONObject` 内部是 `HashMap`，
     *   键序本就不保证（实测 `{"z":1,"a":2,"m":3}` 出来是 `[a, z, m]`）。
     *   `fromJsonOrg` 建的确实是 `LinkedHashMap`，但"装进去的顺序"已经是
     *   `JSONObject.keys()` 给的顺序了 —— 想保序得换解析器，不属本次范围。
     *   这里只钉住"键值对齐全"，不去钉一个本来就不成立的承诺。
     */
    @Test
    fun decodeMapKeepsAllKeysRegardlessOfOrder() {
        val m = Json.decodeMap("""{"z":1,"a":2,"m":3}""")!!
        assertEquals(setOf("z", "a", "m"), m.keys.toSet())
        assertEquals(1, m["z"]); assertEquals(2, m["a"]); assertEquals(3, m["m"])
    }

    @Test
    fun decodeMapNestsMapsAndLists() {
        val m = Json.decodeMap("""{"rules":{"list":"$.data[*]"}}""")!!
        val rules = m["rules"]
        assertTrue("嵌套对象也要还原成 Map（这是规则不丢的关键）", rules is Map<*, *>)
        assertEquals("""$.data[*]""", (rules as Map<*, *>)["list"])

        val l = Json.decodeMap("""{"arr":[1,{"k":2}]}""")!!["arr"]
        assertTrue("嵌套数组要还原成 List", l is List<*>)
        assertTrue("数组里的对象也要是 Map", (l as List<*>)[1] is Map<*, *>)
    }

    @Test
    fun decodeMapReturnsNullForNonObject() {
        assertNull("JSON 数组不是对象 → null", Json.decodeMap("[1,2,3]"))
        assertNull("标量不是对象 → null", Json.decodeMap("\"just a string\""))
        assertNull("数字不是对象 → null", Json.decodeMap("42"))
        assertNull("坏 JSON → null", Json.decodeMap("{ not json"))
        assertNull("空串 → null", Json.decodeMap(""))
    }

    /** `decodeMap` 应与 `decode` 对同一输入保持一致（只是多了类型收窄） */
    @Test
    fun decodeMapAgreesWithDecode() {
        val text = """{"a":{"b":[1,2]},"c":true,"d":null}"""
        assertEquals(Json.decode(text), Json.decodeMap(text))
    }

    // ---------- encode：数值格式化与转义边界 ----------

    @Test
    fun encodeWritesNumbersByKind() {
        assertEquals("整数不带小数点", """{"a":5}""", Json.encode(mapOf("a" to 5)))
        assertEquals("负整数原样", """{"b":-3}""", Json.encode(mapOf("b" to -3L)))
        assertEquals("整数值 Double 不带小数", """{"c":3}""", Json.encode(mapOf("c" to 3.0)))
        assertEquals("非整数值 Double 保留小数", """{"d":3.14}""", Json.encode(mapOf("d" to 3.14)))
        assertEquals("Float 按 Double 输出", """{"e":2.5}""", Json.encode(mapOf("e" to 2.5f)))
    }

    @Test
    fun encodeKeepsNonFiniteTokensWithoutCrashing() {
        assertEquals("NaN 原样保留", """{"n":NaN}""", Json.encode(mapOf("n" to Double.NaN)))
        assertEquals("Infinity 原样保留", """{"i":Infinity}""", Json.encode(mapOf("i" to Double.POSITIVE_INFINITY)))
    }

    @Test
    fun encodeEscapesQuotesAndNewlines() {
        assertEquals("引号与换行被转义", """{"s":"a\"b\nc"}""", Json.encode(mapOf("s" to "a\"b\nc")))
    }
}
