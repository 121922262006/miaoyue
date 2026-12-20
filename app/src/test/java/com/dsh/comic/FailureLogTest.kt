package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 失败留痕的纯逻辑单测。
 *
 * 只测 [FailureLog] 里不碰 Android 的部分（编解码 / 压实 / 清洗）——
 * 这几处一旦出错，症状是「设置页打不开」或「证据静默丢一半」，
 * 而这恰恰是最难在真机上发现的两类故障。
 */
class FailureLogTest {

    private fun e(ts: Long, area: String = "translate", page: Int = 3, msg: String = "OCR 失败", key: String? = null) =
        FailureLog.Entry(ts, area, page, msg, key)

    // ---------- 编解码 ----------

    @Test
    fun encodeDecode_roundTrip() {
        val src = e(1_700_000_000_000L, "render", 12, "第 13 页超时（120 秒）")
        assertEquals(src, FailureLog.decode(FailureLog.encode(src)))
    }

    @Test
    fun encodeDecode_survivesQuotesAndBackslash() {
        // 消息里出现引号/反斜杠是常事：异常 message 里带 JSON、带 Windows 路径
        val src = e(1L, "translate", 0, """他说"错了" C:\temp\a.json""")
        assertEquals(src, FailureLog.decode(FailureLog.encode(src)))
    }

    @Test
    fun decode_rejectsGarbage() {
        assertNull(FailureLog.decode(""))
        assertNull(FailureLog.decode("not json"))
        assertNull(FailureLog.decode("""{"ts":"abc","area":"x","page":1,"msg":"y"}"""))
        // 字段顺序变了也不认（写入端只有本类，格式固定 —— 宁可不认，也别错认）
        assertNull(FailureLog.decode("""{"area":"x","ts":1,"page":1,"msg":"y"}"""))
    }

    @Test
    fun encodeDecode_keyRoundTrip() {
        val src = e(1L, "download", -1, "《书》第1话：404", key = "书|/c1")
        assertEquals(src, FailureLog.decode(FailureLog.encode(src)))
    }

    @Test
    fun decode_oldLineWithoutKeyTreatsKeyNull() {
        // 旧版本落盘的四字段行：缺 key 字段按 null 处理，不能解析失败
        val entry = FailureLog.decode("""{"ts":123,"area":"render","page":5,"msg":"重绘失败"}""")
        assertNull(entry?.key)
        assertEquals("render", entry?.area)
        assertEquals(5, entry?.page)
    }

    @Test
    fun decode_toleratesSurroundingWhitespace() {
        val src = e(2L, "persist", -1, "断点档写入失败")
        assertEquals(src, FailureLog.decode("  " + FailureLog.encode(src) + "\r\n"))
    }

    // ---------- 清洗 ----------

    @Test
    fun sanitize_flattensNewlines() {
        // 换行会把 JSONL 一行拆成两行，整条记录就废了
        assertEquals("a b c", FailureLog.sanitize("a\nb\r\nc"))
    }

    @Test
    fun sanitize_capsLength() {
        val long = "x".repeat(1000)
        assertTrue(FailureLog.sanitize(long).length <= 200)
    }

    // ---------- 压实 ----------

    @Test
    fun trim_dropsExpired() {
        val now = 10_000_000_000_000L
        val day = 24 * 3600 * 1000L
        val kept = FailureLog.trim(listOf(e(now - 8 * day), e(now - 1 * day)), now)
        assertEquals(1, kept.size)
        assertEquals(now - day, kept[0].ts)
    }

    @Test
    fun trim_keepsNewestWhenOverLimit() {
        val now = 10_000_000_000_000L
        val all = (1..10).map { e(now - it * 1000L) }      // 乱序：从新到旧
        val kept = FailureLog.trim(all, now, max = 3)
        assertEquals(3, kept.size)
        // 保留的是最近的 3 条，且按时间升序（旧→新）
        assertEquals(listOf(now - 3000, now - 2000, now - 1000), kept.map { it.ts })
    }

    @Test
    fun trim_handlesEmpty() {
        assertTrue(FailureLog.trim(emptyList(), 1L).isEmpty())
    }

    // ---------- 业务去重键 ----------

    @Test
    fun alreadyRecorded_dedupesSameAreaAndKey() {
        val existing = listOf(e(1L, "download", -1, "失败", key = "书|/c1"))
        assertTrue("同 area+key 已有首条", FailureLog.alreadyRecorded(existing, "download", "书|/c1"))
        assertFalse("不同 key 不重复", FailureLog.alreadyRecorded(existing, "download", "书|/c2"))
        assertFalse("同 key 不同 area 不重复", FailureLog.alreadyRecorded(existing, "update", "书|/c1"))
        assertFalse("key 为 null 不参与去重", FailureLog.alreadyRecorded(existing, "download", null))

        val updateExisting = listOf(e(2L, "update", -1, "请求失败", key = "src|/book"))
        assertTrue("update 同 area+key 已有首条", FailureLog.alreadyRecorded(updateExisting, "update", "src|/book"))
        assertFalse("update 不同 key 不重复", FailureLog.alreadyRecorded(updateExisting, "update", "src|/other"))
    }

    // ---------- 显示名 ----------

    @Test
    fun areaLabel_mapsKnownKeysAndPassesThroughUnknown() {
        assertEquals("翻译", FailureLog.areaLabel("translate"))
        assertEquals("断点", FailureLog.areaLabel("persist"))
        assertEquals("OCR", FailureLog.areaLabel("ocr"))
        assertEquals("渲染", FailureLog.areaLabel("render"))
        assertEquals("下载", FailureLog.areaLabel("download"))
        // 以后新增 area 忘了加映射，退回英文 key，不能显示成空白
        assertEquals("future", FailureLog.areaLabel("future"))
        assertEquals("更新", FailureLog.areaLabel("update"))
    }

    // ---------- 正则的平台兼容 ----------

    @Test
    fun linePattern_noBareClosingBrace() {
        // Android 的 java.util.regex 是 ICU 实现，字符类外的裸 `}` 会抛 PatternSyntaxException，
        // 而 JVM 单测对它很宽松 —— 线上就曾因此让 FailureLog 的 <clinit> 直接失败。
        val p = FailureLog.LINE_PATTERN
        var i = 0
        var inClass = false
        while (i < p.length) {
            when (p[i]) {
                '\\' -> i++          // 跳过被转义的字符
                '[' -> inClass = true
                ']' -> inClass = false
                '}' -> assertTrue("字符类外出现裸 }：index $i", inClass)
            }
            i++
        }
    }
}
