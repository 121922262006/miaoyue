package com.dsh.comic

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R85 / D-12：繁转简显示层纯逻辑测试。 */
class ZhTw2sTest {

    @After fun cleanup() = ZhTw2s.resetExternalDictionary()

    @Test fun convertsCommonTraditionalChars() {
        assertEquals("万国龙珠 软件 网络", ZhTw2s.convert("萬國龍珠 軟體 網路"))
    }

    @Test fun outputLengthAlwaysEqualsInput() {
        val samples = listOf("為什麼會這樣？", "臺灣國際資訊", "這是測試", "繁體中文轉簡體")
        for (s in samples) assertEquals(s.length, ZhTw2s.convert(s).length)
    }

    @Test fun disabledReturnsOriginal() {
        val s = "萬國龍珠"
        assertTrue(s === ZhTw2s.convert(s, enabled = false))
    }

    @Test fun unchangedStringReturnsSameInstance() {
        val s = "这是一段简体文本 123"
        assertTrue(s === ZhTw2s.convert(s))
        assertEquals("", ZhTw2s.convert(""))
    }

    @Test fun phrasesConvertSameLength() {
        assertEquals("为什么", ZhTw2s.convert("為什麼"))
        assertEquals("里面", ZhTw2s.convert("裡面"))
        assertEquals("屏幕", ZhTw2s.convert("螢幕"))
    }

    @Test fun externalDictionaryOverridesAndResetWorks() {
        assertFalse(ZhTw2s.dictLoaded())
        ZhTw2s.setExternalDictionary(mapOf('龍' to '龍')) // 原样映射不应改变
        assertTrue(ZhTw2s.dictLoaded())
        ZhTw2s.setExternalDictionary(mapOf('萬' to '萬'))
        // 外部字表是叠加：未覆盖的字仍按内置表转换
        assertEquals("萬国龙珠", ZhTw2s.convert("萬國龍珠"))
        ZhTw2s.resetExternalDictionary()
        assertEquals("万国龙珠", ZhTw2s.convert("萬國龍珠"))
    }

    @Test fun convertWithUsesGivenTableOnly() {
        val t = mapOf('A' to 'B', '萬' to '万')
        assertEquals("B万", ZhTw2s.convertWith(t, "A萬"))
        assertEquals("A萬", ZhTw2s.convertWith(emptyMap(), "A萬"))
    }
}
