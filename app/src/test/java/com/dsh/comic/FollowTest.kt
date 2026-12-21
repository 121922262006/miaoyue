package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [Follow] 追更名单 JSON 解析容错纯函数契约测试（纯 JVM，不碰 Context / SP / 文件）。
 *
 * 覆盖：正常条目字段保真、空数组、坏 JSON、缺 items 段、sid/url 空跳过、数值字段类型错配
 * 兜底默认值、null 文案、非对象条目丢弃；`parseItem` 直接归一与缺省 key 派生。
 * 落盘/读写路径不在本类覆盖。
 */
class FollowTest {

    @Test
    fun parseList_normalEntryKeepsFields() {
        val json = """
            {"items":[{"key":"s1|https://a/1","sourceId":"s1","bookUrl":"https://a/1",
            "title":"标题","coverUrl":"https://a/c.jpg","lastCount":12,
            "lastCheckAt":1700000000000,"lastNewAt":1700000000001,"totalNew":3}]}
        """.trimIndent()
        val out = Follow.parseList(json)
        assertEquals(1, out.size)
        with(out[0]) {
            assertEquals("s1|https://a/1", key)
            assertEquals("s1", sourceId)
            assertEquals("https://a/1", bookUrl)
            assertEquals("标题", title)
            assertEquals("https://a/c.jpg", coverUrl)
            assertEquals(12, lastCount)
            assertEquals(1700000000000, lastCheckAt)
            assertEquals(1700000000001, lastNewAt)
            assertEquals(3, totalNew)
        }
    }

    @Test
    fun parseList_emptyArrayReturnsEmpty() {
        assertEquals(0, Follow.parseList("""{"items":[]}""").size)
    }

    @Test
    fun parseList_badJsonReturnsEmpty() {
        assertEquals(0, Follow.parseList("{broken json").size)
        assertEquals(0, Follow.parseList("").size)
    }

    @Test
    fun parseList_missingItemsSegmentReturnsEmpty() {
        assertEquals(0, Follow.parseList("""{"version":1}""").size)
    }

    @Test
    fun parseList_dropsEmptySourceIdAndBookUrl() {
        val json = """
            {"items":[
              {"sourceId":"","bookUrl":"https://d"},
              {"sourceId":"s4","bookUrl":""},
              {"sourceId":"s5","bookUrl":"https://e","title":"留"}
            ]}
        """.trimIndent()
        val out = Follow.parseList(json)
        assertEquals(1, out.size)
        assertEquals("s5", out[0].sourceId)
        assertEquals("留", out[0].title)
    }

    @Test
    fun parseList_typeMismatchedNumbersFallBackToDefaults() {
        val json = """
            {"items":[{"sourceId":"s2","bookUrl":"https://b","title":"T",
            "lastCount":"abc","lastCheckAt":"x","lastNewAt":"y","totalNew":"z"}]}
        """.trimIndent()
        val out = Follow.parseList(json)
        assertEquals(1, out.size)
        with(out[0]) {
            assertEquals(-1, lastCount)
            assertEquals(0L, lastCheckAt)
            assertEquals(0L, lastNewAt)
            assertEquals(0, totalNew)
        }
    }

    @Test
    fun parseList_nullTextFieldsBecomeEmpty() {
        val json = """
            {"items":[{"sourceId":"s3","bookUrl":"https://c","title":null,"coverUrl":null}]}
        """.trimIndent()
        val out = Follow.parseList(json)
        assertEquals(1, out.size)
        assertEquals("", out[0].title)
        assertEquals("", out[0].coverUrl)
    }

    @Test
    fun parseList_dropsNonObjectEntries() {
        val json = """
            {"items":[{"sourceId":"s6","bookUrl":"https://f"},42,"x"]}
        """.trimIndent()
        val out = Follow.parseList(json)
        assertEquals(1, out.size)
        assertEquals("s6", out[0].sourceId)
    }

    @Test
    fun parseItem_missingKeyDerivedFromSourceAndUrl() {
        val item = Follow.parseItem(mapOf("sourceId" to "s7", "bookUrl" to "https://g"))
        assertEquals("s7|https://g", item?.key)
    }

    @Test
    fun parseItem_nullSourceIdReturnsNull() {
        assertNull(Follow.parseItem(mapOf("bookUrl" to "https://h")))
        assertNull(Follow.parseItem(mapOf("sourceId" to "", "bookUrl" to "https://h")))
    }

    // ---------- 字段合并（标题/封面兜底） ----------

    @Test
    fun mergeField_nonBlankReplacesOld() {
        assertEquals("新标题", Follow.mergeField("旧标题", "新标题"))
    }

    @Test
    fun mergeField_blankOrEmptyKeepsOld() {
        assertEquals("旧标题", Follow.mergeField("旧标题", "   "))
        assertEquals("旧标题", Follow.mergeField("旧标题", ""))
    }

    // ---------- 上次检查时间分组 ----------

    @Test
    fun lastCheckText_groupsByRecency() {
        val now = 1_000_000_000_000L
        assertEquals("从未检查", "还没检查过", Follow.lastCheckText(0L, now))
        assertEquals("半分钟内", "刚刚检查过", Follow.lastCheckText(now - 30_000L, now))
        assertEquals("按分钟分组", "30 分钟前检查过", Follow.lastCheckText(now - 30 * 60_000L, now))
        assertEquals("按小时分组", "2 小时前检查过", Follow.lastCheckText(now - 2 * 3_600_000L, now))
        assertEquals("满一天按天分组", "1 天前检查过", Follow.lastCheckText(now - 25 * 3_600_000L, now))
        assertEquals("多天按天分组", "3 天前检查过", Follow.lastCheckText(now - 3 * 86_400_000L, now))
        assertEquals("未来时间按刚刚", "刚刚检查过", Follow.lastCheckText(now + 30_000L, now))
    }

    @Test
    fun settingsTitleHidesZeroCount() {
        assertEquals("空名单不挂 0 部", "追更", Follow.settingsTitle(0))
        assertEquals("负数按空名单", "追更", Follow.settingsTitle(-1))
        assertEquals("有名次显示计数", "追更（3 部）", Follow.settingsTitle(3))
    }
}
