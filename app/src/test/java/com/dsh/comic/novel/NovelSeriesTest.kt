package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** R65 / D-08 一期：系列元数据解析 + 手动归组模型纯逻辑单测。 */
class NovelSeriesTest {

    private fun novel(id: String, title: String, series: String = "", index: Double = 0.0) = Novel(
        id = id, title = title, author = "", format = NovelFormat.EPUB, localFile = "$id.epub",
        sizeBytes = 1, chapterCount = 1, totalChars = 1, series = series, seriesIndex = index,
    )

    @Test
    fun cleanNameTrimsCollapsesControlsAndClamps() {
        assertEquals("", NovelSeries.cleanName(null))
        assertEquals("", NovelSeries.cleanName("   "))
        assertEquals("魔法 禁书目录", NovelSeries.cleanName("  魔法\t  \n禁书目录 "))
        assertEquals("ab cd", NovelSeries.cleanName("ab\u0001cd"))
        val long = "长".repeat(120)
        assertEquals(80, NovelSeries.cleanName(long).length)
    }

    @Test
    fun cleanIndexAcceptsPositiveFiniteOnly() {
        assertEquals(2.5, NovelSeries.cleanIndex("2.5"), 0.0)
        assertEquals(0.0, NovelSeries.cleanIndex("-1"), 0.0)
        assertEquals(0.0, NovelSeries.cleanIndex("abc"), 0.0)
        assertEquals(0.0, NovelSeries.cleanIndex("NaN"), 0.0)
        assertEquals(0.0, NovelSeries.cleanIndex("Infinity"), 0.0)
        assertEquals(0.0, NovelSeries.cleanIndex(null), 0.0)
    }

    @Test
    fun parseEpubCalibreSeries() {
        val doc = NovelXml.parse(
            """<package><metadata>
                <meta name="calibre:series" content=" 异世界 冒险 "/>
                <meta name="calibre:series_index" content="3"/>
            </metadata></package>"""
        )
        val m = NovelSeries.parseEpub(doc)
        assertNotNull(m)
        assertEquals("异世界 冒险", m!!.name)
        assertEquals(3.0, m.index, 0.0)
    }

    @Test
    fun parseEpub3BelongsToCollection() {
        val doc = NovelXml.parse(
            """<package><metadata>
                <meta property="belongs-to-collection" id="c1">星海系列</meta>
                <meta refines="#c1" property="group-position">2.5</meta>
            </metadata></package>"""
        )
        val m = NovelSeries.parseEpub(doc)
        assertEquals("星海系列", m!!.name)
        assertEquals(2.5, m.index, 0.0)
    }

    @Test
    fun parseEpubWithoutSeriesReturnsNull() {
        val doc = NovelXml.parse("<package><metadata><title>单独一本</title></metadata></package>")
        assertNull(NovelSeries.parseEpub(doc))
    }

    @Test
    fun parseFb2Sequence() {
        val doc = NovelXml.parse(
            """<FictionBook><description><title-info>
                <sequence name="失落的世界" number="4"/>
            </title-info></description></FictionBook>"""
        )
        val ti = NovelXml.firstByLocal(doc, "title-info")
        val m = NovelSeries.parseFb2(ti)
        assertEquals("失落的世界", m!!.name)
        assertEquals(4.0, m.index, 0.0)
        assertNull(NovelSeries.parseFb2(null))
    }

    @Test
    fun arrangeGroupsSeriesBooksAndSortsByVolume() {
        val list = listOf(
            novel("s3", "卷三", "星海", 3.0),
            novel("x", "无系列"),
            novel("s1", "卷一", "星海", 1.0),
            novel("s0", "无卷序", "星海", 0.0),
            novel("s2", "卷二", "星海", 2.0),
        )
        val out = NovelSeries.arrange(list)
        assertEquals(listOf("s1", "s2", "s3", "s0", "x"), out.map { it.novel.id })
        assertEquals(listOf("星海", "星海", "星海", "星海", ""), out.map { it.group })
    }

    @Test
    fun arrangeManualGroupOverridesAutoAndMovesToFront() {
        val list = listOf(
            novel("a", "A", "旧系列", 1.0),
            novel("b", "B"),
            novel("c", "C", "旧系列", 2.0),
        )
        val g = NovelSeries.Grouping.EMPTY.assign("手动作", listOf("b"))
        val out = NovelSeries.arrange(list, g)
        assertEquals("b", out.first().novel.id)
        assertEquals("手动作", out.first().group)
        assertTrue(out.first().manual)
        assertEquals(listOf("a", "c"), out.drop(1).map { it.novel.id })
    }

    @Test
    fun groupingAssignMovesBookBetweenGroupsAndRemoveCleansEmpty() {
        val g = NovelSeries.Grouping.EMPTY
            .assign("A", listOf("1", "2", "3"))
            .assign("B", listOf("2", "4"))
        assertEquals(listOf("1", "3"), g.idsOf("A"))
        assertEquals(listOf("2", "4"), g.idsOf("B"))
        assertEquals("B", g.groupFor("2"))
        val after = g.remove(listOf("2", "4"))
        assertEquals(1, after.size)
        assertNull(after.groupFor("2"))
        assertEquals(listOf("1", "3"), after.idsOf("A"))
    }

    @Test
    fun groupingCodecRoundTripAndToleratesBadRecords() {
        val g = NovelSeries.Grouping.EMPTY.assign("系列一", listOf("a", "b")).assign("系列二", listOf("c"))
        val json = NovelSeries.GroupingCodec.encode(g)
        val back = NovelSeries.GroupingCodec.decode(json)!!
        assertEquals(g.toMap(), back.toMap())

        // 单条坏记录跳过，其他组保留
        val dirty = """{"version":1,"groups":[{"name":"好组","ids":["a",""]},{"name":"","ids":["x"]},{"name":"坏组"},{"name":"好组2","ids":["b"]}]}"""
        val d = NovelSeries.GroupingCodec.decode(dirty)!!
        assertEquals(listOf("好组", "好组2"), d.names())
        assertEquals(listOf("a"), d.idsOf("好组"))
        // 根 JSON / 版本错误整表拒绝
        assertNull(NovelSeries.GroupingCodec.decode("{bad"))
        assertNull(NovelSeries.GroupingCodec.decode("""{"version":99,"groups":[]}"""))
        assertEquals(NovelSeries.Grouping.EMPTY.toMap(), NovelSeries.GroupingCodec.decode("")!!.toMap())
    }

    @Test
    fun indexCodecPreservesSeriesFieldsAndOldRowsFallback() {
        val list = listOf(novel("a", "A", "星海", 2.0), novel("b", "B"))
        val json = NovelStore.encodeIndex(list)
        val back = NovelStore.decodeIndex(json)
        assertEquals(2, back.size)
        assertEquals("星海", back[0].series)
        assertEquals(2.0, back[0].seriesIndex, 0.0)
        assertEquals("", back[1].series)
        // 旧索引没有 series 字段，应默认空串/0.0 不崩
        val old = """{"version":1,"novels":[{"id":"old","title":"旧","author":"","format":"TXT","localFile":"old.txt","sizeBytes":1,"chapterCount":1,"totalChars":1}]}"""
        val oldBack = NovelStore.decodeIndex(old)
        assertEquals(1, oldBack.size)
        assertEquals("", oldBack[0].series)
        assertEquals(0.0, oldBack[0].seriesIndex, 0.0)
    }
}
