package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 书架合集/标签的编解码。
 *
 * 这份文件会长期躺在用户设备上（还可能被手改、被备份工具搬运），
 * 所以重点测**容错**：坏 JSON、缺字段、脏数据、空记录都不能让书架崩。
 */
class ShelfMetaCodecTest {

    private fun roundTrip(map: Map<String, ShelfMeta.Meta>) =
        ShelfMetaCodec.decode(ShelfMetaCodec.encode(map))

    @Test
    fun collectionAndTagsRoundTrip() {
        val src = mapOf(
            "primary:Comics/a.cbz" to ShelfMeta.Meta("日漫", listOf("完结", "收藏")),
            "primary:Comics/b.cbz" to ShelfMeta.Meta("国漫", emptyList()),
        )
        assertEquals(src, roundTrip(src))
    }

    @Test
    fun onlyTagsEntrySurvives() {
        val src = mapOf("k" to ShelfMeta.Meta("", listOf("待读")))
        val back = roundTrip(src)
        assertEquals("", back["k"]!!.collection)
        assertEquals(listOf("待读"), back["k"]!!.tags)
    }

    @Test
    fun emptyEntriesAreDropped() {
        val src = mapOf(
            "empty" to ShelfMeta.Meta("", emptyList()),
            "kept" to ShelfMeta.Meta("A", emptyList()),
        )
        val back = roundTrip(src)
        assertFalse("空记录不该写进文件（否则越滚越大）", back.containsKey("empty"))
        assertTrue(back.containsKey("kept"))
    }

    @Test
    fun chineseAndSpecialCharsSurvive() {
        // 合集名/标签里出现引号、&、<、emoji 都不能破坏 JSON
        val name = "「神作」& <推荐> \uD83D\uDE0D"
        val src = mapOf("k" to ShelfMeta.Meta(name, listOf("A&B", "<tag>")))
        val back = roundTrip(src)
        assertEquals(name, back["k"]!!.collection)
        assertEquals(listOf("A&B", "<tag>"), back["k"]!!.tags)
    }

    @Test
    fun brokenJsonYieldsEmptyMapNotCrash() {
        assertEquals(emptyMap<String, ShelfMeta.Meta>(), ShelfMetaCodec.decode("{不是 JSON"))
        assertEquals(emptyMap<String, ShelfMeta.Meta>(), ShelfMetaCodec.decode(""))
        assertEquals(emptyMap<String, ShelfMeta.Meta>(), ShelfMetaCodec.decode(null))
        assertEquals(emptyMap<String, ShelfMeta.Meta>(), ShelfMetaCodec.decode("[]"))
        assertEquals(emptyMap<String, ShelfMeta.Meta>(), ShelfMetaCodec.decode("""{"version":1}"""))
    }

    @Test
    fun dirtyValuesAreNormalized() {
        // 老版本/手改可能留下空白、重复标签、非字符串
        val text = """
            {"version":1,"books":{
              "a":{"collection":"  日漫  ","tags":["x","x","  ","y",123]},
              "b":{"collection":""},
              "c":{"tags":[]},
              "":{"collection":"空键要丢掉"}
            }}
        """.trimIndent()
        val back = ShelfMetaCodec.decode(text)
        assertEquals("空白要 trim", "日漫", back["a"]!!.collection)
        assertEquals("去重 + 去空 + 数字转字符串", listOf("x", "y", "123"), back["a"]!!.tags)
        assertFalse("两侧都空的条目丢弃", back.containsKey("b"))
        assertFalse(back.containsKey("c"))
        assertFalse("空 key 丢弃", back.containsKey(""))
    }

    @Test
    fun versionFieldIsWritten() {
        val json = ShelfMetaCodec.encode(mapOf("k" to ShelfMeta.Meta("A", emptyList())))
        assertTrue("要带 version，方便以后迁移", json.contains("\"version\":1"))
        assertTrue(json.contains("\"books\""))
    }
}
