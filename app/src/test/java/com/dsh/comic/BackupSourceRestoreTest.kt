package com.dsh.comic

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份里「源对象 → ComicSource」的还原。
 *
 * 这条路径踩过一个真 bug：用 `JSONObject.opt()` 逐键拼 Map 时，**嵌套的 rules 还是
 * JSONObject**，而 `ComicSource.fromJson` 只认 Map → 规则被静默丢掉，
 * 恢复后源还在但一个都搜不出东西（sources.json 从 5.2 MB 缩成 114 KB）。
 * 所以这里必须锁住「嵌套规则完整还原」。
 */
class BackupSourceRestoreTest {

    @Test
    fun nestedRulesSurviveJsonObjectRoundTrip() {
        // 模拟备份文件里的一个源（嵌套 rules 写法）
        val original = JSONObject(
            """
            {"id":"https://m.ac.qq.com","name":"腾讯漫画（正版）","url":"https://m.ac.qq.com",
             "enabled":true,"locked":true,
             "rules":{"searchUrl":"/search?word={{key}}","searchList":"class.item",
                      "searchName":"class.title@text","chapterList":".chapters a",
                      "chapterUrl":"@href","contentUrl":"img.pic@src"},
             "headers":{"User-Agent":"Android"}}
            """.trimIndent()
        )
        val s = Backup.sourceFrom(original)
        assertNotNull(s)
        s!!
        assertEquals("https://m.ac.qq.com", s.id)
        assertEquals("腾讯漫画（正版）", s.name)
        assertEquals("/search?word={{key}}", s.rules.searchUrl)
        assertEquals("class.item", s.rules.searchList)
        assertEquals("class.title@text", s.rules.searchName)
        assertEquals(".chapters a", s.rules.chapterList)
        assertEquals("@href", s.rules.chapterUrl)
        assertEquals("img.pic@src", s.rules.contentUrl)
        assertEquals("Android", s.headers["User-Agent"])
        assertTrue("锁定标记也要跟着回来", s.locked)
    }

    @Test
    fun flatShapeAlsoRestores() {
        val flat = JSONObject(
            """
            {"ruleId":"src-1","sourceName":"平铺源","sourceUrl":"https://b.example.com",
             "ruleSearchUrl":"/search?q=searchKey","ruleSearchList":"class.item",
             "ruleBookContent":"img.pic@src"}
            """.trimIndent()
        )
        val s = Backup.sourceFrom(flat)
        assertNotNull(s)
        assertEquals("平铺源", s!!.name)
        assertEquals("class.item", s.rules.searchList)
        assertEquals("img.pic@src", s.rules.contentUrl)
    }

    @Test
    fun emptySourceStillParsesWithoutCrash() {
        val s = Backup.sourceFrom(JSONObject("""{"id":"x","name":"空源"}"""))
        assertNotNull(s)
        assertEquals("x", s!!.id)
        assertEquals("", s.rules.searchUrl)
    }

    @Test
    fun sourceOverwriteAllowsExplicitEmptyButNotAllMalformed() {
        assertTrue(Backup.shouldApplySources(arrayLen = 0, parsedCount = 0))
        assertTrue(Backup.shouldApplySources(arrayLen = 2, parsedCount = 1))
        assertFalse(Backup.shouldApplySources(arrayLen = 2, parsedCount = 0))
    }
}
