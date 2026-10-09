package com.dsh.comic

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份里 SharedPreferences 值的编解码。
 *
 * 三个真实风险点，逐一锁住：
 * 1. **StringSet**（订阅已读标记）：`org.json` 不认识 Set，不特殊处理会丢类型，
 *    而 SharedPreferences 读错类型直接 `ClassCastException`；
 * 2. **Int / Long / Float 必须区分**：`getInt` 读到 Long 会崩；
 * 3. **JSON 解析器对数字的还原不统一**：实测 `org.json:json:20240303` 把小数解析成
 *    `java.math.BigDecimal`（Android 自带实现是 Double）——所以编码必须带类型标记。
 */
class BackupValuesTest {

    /** 真走一遍 JSON 字符串：模拟「写文件 → 读回来」。 */
    private fun roundTrip(v: Any?): Any? {
        val json = JSONObject().put("v", BackupValues.encode(v)).toString()
        return BackupValues.decode(JSONObject(json).opt("v"))
    }

    @Test
    fun stringAndBooleanSurvive() {
        assertEquals("abc", roundTrip("abc"))
        assertEquals("", roundTrip(""))
        assertEquals(true, roundTrip(true))
        assertEquals(false, roundTrip(false))
    }

    @Test
    fun integerTypesKeepTheirExactType() {
        assertEquals(42, roundTrip(42))
        assertTrue("Int 必须还原成 Int（SharedPreferences 按类型存取）", roundTrip(42) is Int)
        assertEquals(7L, roundTrip(7L))
        assertTrue("Long 必须还原成 Long", roundTrip(7L) is Long)
    }

    @Test
    fun floatSurvivesDespiteParserDifferences() {
        val back = roundTrip(1.5f)
        assertTrue("浮点必须还原成 Float（SharedPreferences 只有 putFloat）：$back", back is Float)
        assertEquals(1.5f, back as Float, 0.0001f)

        // 0.0 / 整数型浮点也要保持 Float（否则会退化成 Int 语义）
        val zero = roundTrip(0.0f)
        assertTrue(zero is Float)
        assertEquals(0.0f, zero as Float, 0.0001f)
    }

    @Test
    fun stringSetRoundTripsAsSet() {
        val src = setOf("guid-1", "guid-2")
        val back = roundTrip(src)
        assertTrue("必须是 Set，否则 SharedPreferences 会类型冲突：$back", back is Set<*>)
        assertEquals(src, (back as Set<*>).map { it.toString() }.toSet())
    }

    @Test
    fun emptySetSurvives() {
        val back = roundTrip(emptySet<String>())
        assertTrue(back is Set<*>)
        assertTrue((back as Set<*>).isEmpty())
    }

    @Test
    fun encodingIsTypeTagged() {
        assertEquals("i", (BackupValues.encode(1) as JSONObject).optString("__t"))
        assertEquals("l", (BackupValues.encode(1L) as JSONObject).optString("__t"))
        assertEquals("f", (BackupValues.encode(1.0f) as JSONObject).optString("__t"))
        assertEquals("s", (BackupValues.encode(setOf("a")) as JSONObject).optString("__t"))
    }

    @Test
    fun legacyUntaggedScalarsStillDecode() {
        // 兼容手改/旧版备份：没有 __t 标记的标量原样返回
        assertEquals("x", BackupValues.decode("x"))
        assertEquals(true, BackupValues.decode(true))
        assertEquals(5, BackupValues.decode(5))
    }

    @Test
    fun unknownShapesDecodeToNullSoCallerRemoves() {
        assertNull(BackupValues.decode(JSONObject().put("__t", "weird")))
        assertNull(BackupValues.decode(null))
        assertNull(BackupValues.decode(listOf(1, 2)))
    }
}
