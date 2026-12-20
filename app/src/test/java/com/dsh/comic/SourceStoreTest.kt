package com.dsh.comic

import com.dsh.comic.source.ComicSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SourceStore] 覆盖合并白名单与导入解析纯函数契约测试（纯 JVM，不碰 Context / SP / 文件）。
 *
 * A1：`mergeExisting` 覆盖已存在源时保留启用/失败/锁定与体检分、总档、体检时间，
 * 同时 incoming 的名称/规则照常更新。
 * A2：`parseImport` 单嵌套 / 平铺 / 数组 / 仓库快照四形态，缺规则或空 id 被过滤，坏 JSON 返空。
 */
class SourceStoreTest {

    // ============ A1：mergeExisting 覆盖保留 ============

    @Test
    fun mergeExisting_preservesHealthAndLockWhileUpdatingNameAndRules() {
        val old = ComicSource(id = "s1", name = "旧名").apply {
            healthScore = 7
            healthTotal = 3
            healthCheckedAt = 123_456L
            failCount = 2
            locked = true
            lastOkAt = 999L
            lastError = "旧错"
            lastFailedAt = 888L
        }
        val incoming = ComicSource(id = "s1", name = "新名").apply {
            rules.searchUrl = "https://x/search"
        }

        val merged = SourceStore.mergeExisting(old, incoming)

        // incoming 的名称与规则照常更新
        assertEquals("新名", merged.name)
        assertEquals("https://x/search", merged.rules.searchUrl)
        // 体检状态从旧源保留
        assertEquals(7, merged.healthScore)
        assertEquals(3, merged.healthTotal)
        assertEquals(123_456L, merged.healthCheckedAt)
        // 既有保留口径不变：失败计数 / 锁定 / 成功时间 / 错误 / 失败时间
        assertEquals(2, merged.failCount)
        assertTrue(merged.locked)
        assertEquals(999L, merged.lastOkAt)
        assertEquals("旧错", merged.lastError)
        assertEquals(888L, merged.lastFailedAt)
    }

    // ============ A2：parseImport 多形态解析 ============

    @Test
    fun parseImport_nestedSingleSource() {
        val text = """{"id":"s1","name":"源一","rules":{"searchUrl":"https://a/search"}}"""
        val out = SourceStore.parseImport(text)
        assertEquals(1, out.size)
        assertEquals("s1", out[0].id)
        assertEquals("源一", out[0].name)
        assertEquals("https://a/search", out[0].rules.searchUrl)
    }

    @Test
    fun parseImport_flatSource() {
        val text = """{"ruleId":"s2","bookSourceName":"平铺","ruleSearchUrl":"https://b/search"}"""
        val out = SourceStore.parseImport(text)
        assertEquals(1, out.size)
        assertEquals("s2", out[0].id)
        assertEquals("平铺", out[0].name)
        assertEquals("https://b/search", out[0].rules.searchUrl)
    }

    @Test
    fun parseImport_arrayOfSources() {
        val text = """
            [
              {"id":"s1","rules":{"searchUrl":"https://a/search"}},
              {"ruleId":"s2","ruleSearchUrl":"https://b/search"}
            ]
        """.trimIndent()
        val out = SourceStore.parseImport(text)
        assertEquals(2, out.size)
    }

    @Test
    fun parseImport_repoSnapshotWithSourcesArray() {
        val text = """
            {"sources":[
              {"id":"s1","rules":{"searchUrl":"https://a/search"}},
              {"ruleId":"s2","ruleSearchUrl":"https://b/search"}
            ]}
        """.trimIndent()
        val out = SourceStore.parseImport(text)
        assertEquals(2, out.size)
    }

    @Test
    fun parseImport_dropsEmptyIdAndRulelessSources() {
        val text = """
            [
              {"id":"","rules":{"searchUrl":"https://a/search"}},
              {"id":"s3","rules":{}}
            ]
        """.trimIndent()
        val out = SourceStore.parseImport(text)
        assertTrue(out.isEmpty())
    }

    @Test
    fun parseImport_badJsonReturnsEmpty() {
        assertTrue(SourceStore.parseImport("{broken json").isEmpty())
        assertTrue(SourceStore.parseImport("").isEmpty())
    }
}
