package com.dsh.comic.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对齐 comic-forge `engine/test/comic_source_test.dart` 的「ComicSource 模型」组。
 *
 * 未移植（依赖尚未移植的模块，属计划里的「后置」项）：
 * - 「内置快照多数源导入后 searchUrl 非空」需 `store-snapshot/store.json`（且按既定纪律
 *   **不把 493 条社区源快照打进喵阅**）；
 * - 「RepoRef 解析」组依赖 `store/repo_client.dart`（源订阅，后置）。
 */
class ComicSourceTest {

    @Test
    fun ppcatFlatKeys_toNestedRules() {
        val s = ComicSource.fromPpcatFlat(
            mapOf(
                "ruleId" to "src-1",
                "sourceName" to "测试源",
                "sourceGroup" to "测试组",
                "sourceUrl" to "https://m.example.com",
                "enabled" to true,
                "weight" to 5,
                "ruleSearchList" to "class.item",
                "ruleSearchName" to "class.title@text",
                "ruleSearchNoteUrl" to "a@href",
                "ruleChapterList" to "class.chapter",
                "ruleContentUrl" to "tag.a@href",
                "ruleBookContent" to "img.pic@src",
            )
        )
        assertEquals("src-1", s.id)
        assertEquals("测试源", s.name)
        assertEquals(5, s.weight)
        assertEquals("class.item", s.rules.searchList)
        assertEquals("class.title@text", s.rules.searchName)
        assertEquals("a@href", s.rules.searchBookUrl)
        assertEquals("class.chapter", s.rules.chapterList)
        // 真实语义：ruleContentUrl=章节链接，ruleBookContent=取图规则
        assertEquals("tag.a@href", s.rules.chapterUrl)
        assertEquals("img.pic@src", s.rules.contentUrl)
    }

    @Test
    fun ruleSearchUrl_normalizedToRulesSearchUrl() {
        val s = ComicSource.fromPpcatFlat(
            mapOf(
                "bookSourceName" to "腾讯漫画（正版）",
                "bookSourceUrl" to "https://m.ac.qq.com",
                "ruleSearchUrl" to "/search/result?word=searchKey&page=searchPage&pageSize=30&style=items",
                "ruleSearchList" to "class.item",
                "headers" to mapOf("User-Agent" to "Android"),
            )
        )
        assertTrue(s.rules.searchUrl.contains("searchKey"))
        assertEquals("Android", s.headers["User-Agent"])
    }

    @Test
    fun searchUrlVsRuleSearchUrl_precedence() {
        val viaNestedName = ComicSource.fromPpcatFlat(
            mapOf(
                "bookSourceName" to "甲",
                "bookSourceUrl" to "https://m.example.com",
                "searchUrl" to "https://m.example.com/search?q={{key}}",
            )
        )
        assertTrue(viaNestedName.rules.searchUrl.contains("{{key}}"))

        val both = ComicSource.fromPpcatFlat(
            mapOf(
                "bookSourceName" to "乙",
                "bookSourceUrl" to "https://m.example.com",
                "ruleSearchUrl" to "/legacy?q=searchKey",
                "searchUrl" to "https://m.example.com/search?q={{key}}",
            )
        )
        assertTrue(both.rules.searchUrl.contains("{{key}}"))
    }

    @Test
    fun fromJson_topLevelRuleSearchUrlAlsoNormalized() {
        val s = ComicSource.fromJson(
            mapOf(
                "id" to "https://m.example.com",
                "name" to "丙",
                "url" to "https://m.example.com",
                "ruleSearchUrl" to "/search?q=searchKey",
            )
        )
        assertEquals("/search?q=searchKey", s.rules.searchUrl)
    }

    @Test
    fun nestedJson_roundTrip() {
        val s = ComicSource.fromJson(
            mapOf(
                "id" to "a1",
                "name" to "甲",
                "enabled" to true,
                "headers" to mapOf("Referer" to "https://img.example.com"),
                "rules" to mapOf(
                    "searchUrl" to "https://m.example.com/search?q={{key}}",
                    "searchList" to ".item",
                    "searchName" to ".title@text",
                ),
            )
        )
        assertEquals("https://img.example.com", s.headers["Referer"])
        assertTrue(s.rules.searchUrl.contains("{{key}}"))
        val back = ComicSource.fromJson(s.toJson())
        assertEquals(".item", back.rules.searchList)
        assertEquals("甲", back.name)
    }

    @Test
    fun healthFields_roundTrip() {
        val s = ComicSource.fromJson(
            mapOf(
                "id" to "h1",
                "name" to "失效源",
                "lastError" to "HTTP 404 for https://x.example.com/s",
                "lastFailedAt" to 1757150000000L,
                "failCount" to 4,
                "lastOkAt" to 1757000000000L,
            )
        )
        assertEquals(4, s.failCount)
        assertTrue(s.isUnhealthy)
        val back = ComicSource.fromJson(s.toJson())
        assertEquals(s.lastError, back.lastError)
        assertEquals(1757150000000L, back.lastFailedAt)
        assertEquals(4, back.failCount)
        assertEquals(1757000000000L, back.lastOkAt)
    }

    @Test
    fun healthFields_defaultsAndWrongTypeTolerance() {
        val s = ComicSource.fromJson(mapOf("id" to "h2", "failCount" to "oops"))
        assertEquals(0, s.failCount)
        assertFalse(s.isUnhealthy)
        assertEquals("", s.lastError)
        val back = ComicSource.fromJson(s.toJson())
        assertFalse(back.toJson().containsKey("failCount"))
    }

    @Test
    fun fromPpcatFlat_healthFieldsAreZero() {
        val s = ComicSource.fromPpcatFlat(
            mapOf(
                "bookSourceName" to "新源",
                "bookSourceUrl" to "https://m.example.com",
                "ruleSearchUrl" to "/search?q=searchKey",
            )
        )
        assertEquals(0, s.failCount)
        assertEquals(0L, s.lastOkAt)
        assertFalse(s.isUnhealthy)
    }

    @Test
    fun lockedAndHealthScore_roundTrip() {
        val s = ComicSource.fromJson(
            mapOf(
                "id" to "h3",
                "name" to "锁定的源",
                "rules" to mapOf("searchUrl" to "/s"),
                "locked" to true,
                "healthScore" to 3,
                "healthTotal" to 3,
                "healthCheckedAt" to 1791538130186L,
            )
        )
        assertTrue("锁标记必须能读出来（否则批量删除会误删）", s.locked)
        assertEquals(3, s.healthScore)
        assertEquals(3, s.healthTotal)
        assertEquals(1791538130186L, s.healthCheckedAt)

        val back = ComicSource.fromJson(s.toJson())
        assertTrue(back.locked)
        assertEquals(3, back.healthScore)
        assertEquals(3, back.healthTotal)
        assertEquals(1791538130186L, back.healthCheckedAt)
    }

    @Test
    fun untouchedSourceDoesNotPersistHealthFields() {
        val s = ComicSource.fromJson(mapOf("id" to "h4", "name" to "没体检过"))
        assertFalse(s.locked)
        assertEquals(0, s.healthCheckedAt)
        val json = s.toJson()
        assertFalse("没体检过的源不该写体检字段（保持 JSON 干净）", json.containsKey("healthCheckedAt"))
        assertFalse("未锁定不该写 locked", json.containsKey("locked"))
    }
}
