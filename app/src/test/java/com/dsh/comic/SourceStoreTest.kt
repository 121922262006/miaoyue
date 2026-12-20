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

    // ============ A3：健康回报 / 体检结论落源矩阵 ============

    private fun sourceWithHistory() = ComicSource(id = "s1", name = "源一").apply {
        failCount = 2
        lastError = "旧错"
        lastFailedAt = 888L
        lastOkAt = 999L
    }

    @Test
    fun health_successResetsFailCountAndError() {
        val s = sourceWithHistory()
        SourceStore.applyHealthReport(s, ok = true, error = "", now = 1000L)
        assertEquals(1000L, s.lastOkAt)
        assertEquals("", s.lastError)
        assertEquals(0, s.failCount)
        // 未涉及的旧时间保留
        assertEquals(888L, s.lastFailedAt)
    }

    @Test
    fun health_failureIncrementsCountAndStoresError() {
        val s = sourceWithHistory()
        SourceStore.applyHealthReport(s, ok = false, error = "新错", now = 1000L)
        assertEquals(1000L, s.lastFailedAt)
        assertEquals("新错", s.lastError)
        assertEquals(3, s.failCount)
        // 未涉及的旧成功时间保留
        assertEquals(999L, s.lastOkAt)
    }

    @Test
    fun health_repeatedReportsLastWins() {
        // 同一次批次多次回报：最后一次定状态，失败计数不按次数累加
        val s = sourceWithHistory()
        SourceStore.applyHealthReport(s, ok = true, error = "", now = 1000L)
        SourceStore.applyHealthReport(s, ok = false, error = "末态错", now = 1001L)
        assertEquals(1, s.failCount)
        assertEquals("末态错", s.lastError)
        assertEquals(1001L, s.lastFailedAt)

        val s2 = sourceWithHistory()
        SourceStore.applyHealthReport(s2, ok = false, error = "先失败", now = 1000L)
        SourceStore.applyHealthReport(s2, ok = true, error = "", now = 1001L)
        assertEquals(0, s2.failCount)
        assertEquals("", s2.lastError)
        assertEquals(1001L, s2.lastOkAt)
    }

    @Test
    fun probe_fullSuccessClearsErrorAndCount() {
        val s = sourceWithHistory()
        SourceStore.applyProbeReport(s, score = 10, total = 10, note = "", now = 1000L)
        assertEquals(10, s.healthScore)
        assertEquals(10, s.healthTotal)
        assertEquals(1000L, s.healthCheckedAt)
        assertEquals(1000L, s.lastOkAt)
        assertEquals("", s.lastError)
        assertEquals(0, s.failCount)
    }

    @Test
    fun probe_partialSuccessKeepsFailCountAndNote() {
        // 半成功（0 < score < total）：不算健康通过，历史 failCount 原样保留，不记最近成功
        val s = sourceWithHistory()
        SourceStore.applyProbeReport(s, score = 4, total = 10, note = "部分章节失效", now = 1000L)
        assertEquals(4, s.healthScore)
        assertEquals(10, s.healthTotal)
        assertEquals(1000L, s.healthCheckedAt)
        assertEquals(2, s.failCount)
        assertEquals(999L, s.lastOkAt)
        assertEquals("部分章节失效", s.lastError)
    }

    @Test
    fun probe_partialSuccessWithCleanHistoryKeepsZeroCount() {
        // 无历史失败的源：半成功也不累加，failCount 保持 0，不写 lastOkAt
        val s = ComicSource(id = "s2", name = "干净源")
        SourceStore.applyProbeReport(s, score = 4, total = 10, note = "部分失效", now = 1000L)
        assertEquals(0, s.failCount)
        assertEquals("部分失效", s.lastError)
        assertEquals(0L, s.lastOkAt)
    }

    @Test
    fun probe_allFailIncrementsCountAndStoresNote() {
        val s = sourceWithHistory()
        SourceStore.applyProbeReport(s, score = 0, total = 10, note = "全站打不开", now = 1000L)
        assertEquals(0, s.healthScore)
        assertEquals(10, s.healthTotal)
        assertEquals(1000L, s.lastFailedAt)
        assertEquals("全站打不开", s.lastError)
        assertEquals(3, s.failCount)
    }

    @Test
    fun probe_repeatedReportsLastWins() {
        // 重复回报：末态覆盖；半成功/全失败计数口径以最后一次为准
        val s = sourceWithHistory()
        SourceStore.applyProbeReport(s, score = 10, total = 10, note = "", now = 1000L)
        SourceStore.applyProbeReport(s, score = 0, total = 10, note = "末态全挂", now = 1001L)
        assertEquals(0, s.healthScore)
        assertEquals(1, s.failCount)
        assertEquals("末态全挂", s.lastError)

        val s2 = sourceWithHistory()
        SourceStore.applyProbeReport(s2, score = 0, total = 10, note = "先全挂", now = 1000L)
        SourceStore.applyProbeReport(s2, score = 10, total = 10, note = "", now = 1001L)
        assertEquals(10, s2.healthScore)
        assertEquals(0, s2.failCount)
        assertEquals("", s2.lastError)
    }
}
