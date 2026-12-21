package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SourceResolver] 选源纯逻辑契约测试（纯 JVM，不碰 Context / 网络）。
 *
 * 覆盖：书名匹配度、更新时间容错解析、新鲜度衰减、加权评分方向。
 * 时间相关用例都注入固定 [now]，避免依赖墙钟。
 */
class SourceResolverTest {

    private val now = 1_700_000_000_000L
    private val dayMs = 86_400_000L

    // ============ nameMatch 书名匹配 ============

    @Test
    fun nameMatch_emptyOrBlankIsZero() {
        assertEquals(0.0, SourceResolver.nameMatch("", "abc"), 1e-9)
        assertEquals(0.0, SourceResolver.nameMatch("   ", "x"), 1e-9)
        assertEquals(0.0, SourceResolver.nameMatch("abc", ""), 1e-9)
    }

    @Test
    fun nameMatch_exactIsOnePointZero() {
        assertEquals(1.0, SourceResolver.nameMatch("火影忍者", "火影忍者"), 1e-9)
        assertEquals("大小写不敏感", 1.0, SourceResolver.nameMatch("NARUTO", "naruto"), 1e-9)
    }

    @Test
    fun nameMatch_containmentIsZeroPointSeven() {
        assertEquals(0.7, SourceResolver.nameMatch("火影忍者博人传", "火影忍者"), 1e-9)
        assertEquals(0.7, SourceResolver.nameMatch("火影忍者", "火影忍者博人传"), 1e-9)
    }

    @Test
    fun nameMatch_unrelatedIsZero() {
        assertEquals(0.0, SourceResolver.nameMatch("海贼王", "火影忍者"), 1e-9)
    }

    // ============ parseTimeMs 容错解析 ============

    @Test
    fun parseTimeMs_relativeMinutesHoursDays() {
        assertEquals(now - 3 * 3_600_000L, SourceResolver.parseTimeMs("3 小时前", now))
        assertEquals(now - 30 * 60_000L, SourceResolver.parseTimeMs("30 分钟前", now))
        assertEquals(now - 2 * dayMs, SourceResolver.parseTimeMs("2 天前", now))
    }

    @Test
    fun parseTimeMs_yesterdayTodayJustNow() {
        assertEquals(now - dayMs, SourceResolver.parseTimeMs("昨天", now))
        assertEquals(now, SourceResolver.parseTimeMs("今天", now))
        assertEquals(now, SourceResolver.parseTimeMs("刚刚", now))
    }

    @Test
    fun parseTimeMs_relativeWeeksMonthsAndBeforeYesterday() {
        assertEquals(now - 7 * dayMs, SourceResolver.parseTimeMs("1 周前", now))
        assertEquals(now - 14 * dayMs, SourceResolver.parseTimeMs("2 周前", now))
        // 月按 30 天近似，与新鲜度的天粒度一致
        assertEquals(now - 60 * dayMs, SourceResolver.parseTimeMs("2 个月前", now))
        assertEquals(now - 2 * dayMs, SourceResolver.parseTimeMs("前天", now))
    }

    @Test
    fun parseTimeMs_isoDateAndMonthDayAreParsable() {
        assertTrue("YYYY-MM-DD 解析成功", SourceResolver.parseTimeMs("2024-05-01", now) > 0)
        assertTrue("MM-DD 解析成功（按当前年份）", SourceResolver.parseTimeMs("10-17", now) > 0)
    }

    @Test
    fun parseTimeMs_emptyAndGarbageAreZero() {
        assertEquals(0L, SourceResolver.parseTimeMs("", now))
        assertEquals(0L, SourceResolver.parseTimeMs("   ", now))
        assertEquals(0L, SourceResolver.parseTimeMs("乱七八糟", now))
    }

    // ============ freshness 新鲜度衰减 ============

    @Test
    fun freshness_missingTimestampIsZero() {
        assertEquals(0.0, SourceResolver.freshness(0L, now), 1e-9)
        assertEquals(0.0, SourceResolver.freshness(-1L, now), 1e-9)
    }

    @Test
    fun freshness_nowIsOneAndSevenDaysIsHalf() {
        assertEquals(1.0, SourceResolver.freshness(now, now), 1e-9)
        assertEquals(0.5, SourceResolver.freshness(now - 7 * dayMs, now), 1e-9)
    }

    @Test
    fun freshness_olderIsLower() {
        val fresh = SourceResolver.freshness(now, now)
        val weekOld = SourceResolver.freshness(now - 7 * dayMs, now)
        val monthOld = SourceResolver.freshness(now - 30 * dayMs, now)
        assertTrue("越新分越高", fresh > weekOld)
        assertTrue("越旧分越低", weekOld > monthOld)
    }

    // ============ score 加权方向 ============

    @Test
    fun score_baselineWeightedSum() {
        // 100 章 / 最新 / 健康 100 / 热度 50 / 匹配 1.0 → 0.09 + 0.30 + 0.15 + 0.10 = 0.64
        assertEquals(0.64, SourceResolver.score(100, now, 100, 50, 1.0, now), 1e-9)
    }

    @Test
    fun score_moreChaptersScoresHigher() {
        val fewer = SourceResolver.score(100, now, 100, 50, 1.0, now)
        val more = SourceResolver.score(200, now, 100, 50, 1.0, now)
        assertTrue("章节数多的得分更高", more > fewer)
    }

    @Test
    fun score_fresherScoresHigher() {
        val stale = SourceResolver.score(100, now - 30 * dayMs, 100, 50, 1.0, now)
        val fresh = SourceResolver.score(100, now, 100, 50, 1.0, now)
        assertTrue("更新更近的得分更高", fresh > stale)
    }

    @Test
    fun score_healthierSourceScoresHigher() {
        val weak = SourceResolver.score(100, now, 0, 50, 1.0, now)
        val strong = SourceResolver.score(100, now, 100, 50, 1.0, now)
        assertTrue("健康分高的源得分更高", strong > weak)
    }

    @Test
    fun score_matchZeroKillsHeatBonus() {
        val matched = SourceResolver.score(100, now, 100, 50, 1.0, now)
        val unmatched = SourceResolver.score(100, now, 100, 50, 0.0, now)
        assertTrue("匹配度为 0 时热度加分不计入", matched > unmatched)
    }

    @Test
    fun score_clampsOutOfRangeInputs() {
        // 章节数超出 500 归一上限，按 500 计（不继续拉高总分）
        assertEquals(
            SourceResolver.score(500, now, 100, 50, 1.0, now),
            SourceResolver.score(2000, now, 100, 50, 1.0, now),
            1e-9
        )
        // 健康分负数夹到 0
        assertEquals(
            SourceResolver.score(100, now, 0, 50, 1.0, now),
            SourceResolver.score(100, now, -30, 50, 1.0, now),
            1e-9
        )
        // 热度超出 50 封顶，按 50 计
        assertEquals(
            SourceResolver.score(100, now, 100, 50, 1.0, now),
            SourceResolver.score(100, now, 100, 200, 1.0, now),
            1e-9
        )
    }
}
