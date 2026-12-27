package com.dsh.comic

import com.dsh.comic.source.RiskControl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R47 / A-07：站点风控门控（429 / 业务码 210）纯逻辑测试。
 * 不联网：只测 Retry-After / 文本秒数解析、命中分类、信号编解码、内存冷却闸门。
 */
class RiskControlTest {

    @After
    fun tearDown() = RiskControl.clearAll()

    @Test
    fun retryAfterSecondsParsed() {
        assertEquals(15_000L, RiskControl.parseRetryAfter("15", 1_000_000L))
        assertEquals(0L, RiskControl.parseRetryAfter("0", 1_000_000L))
    }

    @Test
    fun retryAfterInvalidReturnsNull() {
        assertNull(RiskControl.parseRetryAfter(null, 0L))
        assertNull(RiskControl.parseRetryAfter("", 0L))
        assertNull(RiskControl.parseRetryAfter("abc", 0L))
        assertNull(RiskControl.parseRetryAfter("-3", 0L))
    }

    @Test
    fun retryAfterHttpDateParsed() {
        val now = 1_700_000_000_000L
        val future = now + 25_000L
        val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        val parsed = RiskControl.parseRetryAfter(fmt.format(java.util.Date(future)), now)
        assertEquals(25_000L, parsed)
    }

    @Test
    fun waitSecondsFromChineseText() {
        assertEquals(30_000L, RiskControl.parseWaitFromText("操作太频繁，请等待 30 秒后重试"))
        assertEquals(5_000L, RiskControl.parseWaitFromText("稍后 5 秒再试"))
    }

    @Test
    fun waitSecondsFromEnglishText() {
        assertEquals(12_000L, RiskControl.parseWaitFromText("Too fast, retry in 12s"))
        assertEquals(8_000L, RiskControl.parseWaitFromText("please wait 8 seconds"))
    }

    @Test
    fun waitSecondsClampedToRange() {
        assertEquals(60_000L, RiskControl.parseWaitFromText("请等待 999 秒"))
        assertEquals(1_000L, RiskControl.parseWaitFromText("等待 0 秒"))
        assertNull(RiskControl.parseWaitFromText("风控校验失败"))
        assertNull(RiskControl.parseWaitFromText(null))
    }

    @Test
    fun businessRiskCodeDetected() {
        assertTrue(RiskControl.isBusinessRiskCode("""{"code":210,"msg":"risk"}"""))
        assertTrue(RiskControl.isBusinessRiskCode("""{"code" : 210 }"""))
        assertFalse(RiskControl.isBusinessRiskCode("""{"code":200,"msg":"ok"}"""))
        assertFalse(RiskControl.isBusinessRiskCode("""{"code":2100}"""))
        assertFalse(RiskControl.isBusinessRiskCode(null))
    }

    @Test
    fun businessRiskCodeIgnoresLargeBodies() {
        val big = "{" + " ".repeat(3000) + "\"code\":210}"
        assertFalse(RiskControl.isBusinessRiskCode(big))
    }

    @Test
    fun http429WithRetryAfterHeaderIsShortWait() {
        val hit = RiskControl.classify(429, "20", null, 1_000L)
        assertEquals(RiskControl.Hit.ShortWait(20_000L), hit)
    }

    @Test
    fun http429WithTextWaitIsShortWait() {
        val hit = RiskControl.classify(429, null, "请等待 45 秒后再试", 1_000L)
        assertEquals(RiskControl.Hit.ShortWait(45_000L), hit)
    }

    @Test
    fun http429WithoutWaitSignalBlocksForCooldown() {
        val hit = RiskControl.classify(429, null, null, 1_000L)
        assertEquals(RiskControl.Hit.Block(RiskControl.COOLDOWN_MS), hit)
    }

    @Test
    fun http429WithTooLongRetryAfterBlocks() {
        // Retry-After 超过 60s 上限：不进短等待，直接冷却
        val hit = RiskControl.classify(429, "3600", null, 1_000L)
        assertEquals(RiskControl.Hit.Block(RiskControl.COOLDOWN_MS), hit)
    }

    @Test
    fun businessCode210IsRisk() {
        val hit = RiskControl.classify(200, null, """{"code":210,"msg":"请等待 10 秒"}""", 1_000L)
        assertEquals(RiskControl.Hit.ShortWait(10_000L), hit)
        val block = RiskControl.classify(200, null, """{"code":210}""", 1_000L)
        assertEquals(RiskControl.Hit.Block(RiskControl.COOLDOWN_MS), block)
    }

    @Test
    fun otherErrorsAreNotRisk() {
        listOf(400, 401, 403, 404, 500, 503).forEach {
            assertEquals("HTTP $it 不应算风控", RiskControl.Hit.None, RiskControl.classify(it, null, null, 1_000L))
        }
    }

    @Test
    fun signalEncodeDecodeRoundTrip() {
        val wait = RiskControl.Hit.ShortWait(15_000L)
        val block = RiskControl.Hit.Block(RiskControl.COOLDOWN_MS)
        val ws = RiskControl.signal(wait)
        val bs = RiskControl.signal(block)
        assertTrue(ws!!.startsWith("RISK_WAIT:"))
        assertTrue(bs!!.startsWith("RISK_BLOCK:"))
        assertEquals(wait, RiskControl.decodeSignal("$ws HTTP 429 for https://x"))
        assertEquals(block, RiskControl.decodeSignal("$bs HTTP 429 for https://x"))
        assertNull(RiskControl.signal(RiskControl.Hit.None))
    }

    @Test
    fun decodeSignalRejectsMalformed() {
        assertNull(RiskControl.decodeSignal(null))
        assertNull(RiskControl.decodeSignal("HTTP 429 for x"))
        assertNull(RiskControl.decodeSignal("RISK_WAIT:abc HTTP 429"))
        assertNull(RiskControl.decodeSignal("RISK_BLOCK:0 HTTP 429"))
    }

    @Test
    fun gateBlockAndExpiry() {
        val now = 1_000_000L
        val until = RiskControl.block("src-1", RiskControl.COOLDOWN_MS, now)
        assertEquals(now + RiskControl.COOLDOWN_MS, until)
        assertTrue(RiskControl.isBlocked("src-1", now + 1))
        assertEquals(RiskControl.COOLDOWN_MS - 1, RiskControl.remainingMs("src-1", now + 1))
        assertFalse(RiskControl.isBlocked("src-1", until))
        assertEquals(0L, RiskControl.remainingMs("src-1", until + 100))
        assertFalse(RiskControl.isBlocked("src-other", now + 1))
    }

    @Test
    fun gateKeepsLongerCooldown() {
        val now = 5_000L
        val first = RiskControl.block("src-2", 60_000L, now)
        val second = RiskControl.block("src-2", 10_000L, now)
        assertEquals(first, second)
        assertEquals(first, RiskControl.blockedUntil("src-2"))
        assertEquals("触发网站风控", RiskControl.reason("src-2"))
    }

    @Test
    fun gateClearRemovesBlock() {
        RiskControl.block("src-3", 60_000L, 1_000L)
        assertTrue(RiskControl.isBlocked("src-3", 2_000L))
        RiskControl.clear("src-3")
        assertFalse(RiskControl.isBlocked("src-3", 2_000L))
        assertEquals(0L, RiskControl.blockedUntil("src-3"))
    }

    @Test
    fun describeRemainingFormats() {
        assertEquals("", RiskControl.describeRemaining(0L))
        assertEquals("1 分钟", RiskControl.describeRemaining(1_000L))
        assertEquals("5 分钟", RiskControl.describeRemaining(5 * 60_000L))
        assertEquals("1 小时 30 分钟", RiskControl.describeRemaining(90 * 60_000L))
        assertEquals("2 小时 0 分钟", RiskControl.describeRemaining(120 * 60_000L))
    }
}