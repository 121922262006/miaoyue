package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * [PageLoadFeedback] 纯 JVM 用例：慢加载阈值、加载文案、失败原因分类与连续失败文案升级、计数器清理与容量淘汰。
 */
class PageLoadFeedbackTest {

    @Test
    fun slowHintOnlyAppearsAfterThreshold() {
        assertFalse(PageLoadFeedback.shouldShowSlowHint(0))
        assertFalse(PageLoadFeedback.shouldShowSlowHint(599))
        assertTrue(PageLoadFeedback.shouldShowSlowHint(600))
        assertTrue(PageLoadFeedback.shouldShowSlowHint(5000))
        assertFalse(PageLoadFeedback.shouldShowSlowHint(-10))
    }

    @Test
    fun loadingTextUsesOneBasedPageNumberAndClampsNegative() {
        assertEquals("第 1 页加载中…", PageLoadFeedback.loadingText(0))
        assertEquals("第 12 页加载中…", PageLoadFeedback.loadingText(11))
        assertEquals("第 1 页加载中…", PageLoadFeedback.loadingText(-3))
    }

    @Test
    fun classifyDistinguishesNullDecodeReadExceptionAndBounds() {
        assertEquals(PageLoadFeedback.FailKind.DECODE_FAILED, PageLoadFeedback.classify(null))
        assertEquals(
            PageLoadFeedback.FailKind.READ_FAILED,
            PageLoadFeedback.classify(IOException("zip entry CRC mismatch"))
        )
        assertEquals(
            PageLoadFeedback.FailKind.OUT_OF_RANGE,
            PageLoadFeedback.classify(IndexOutOfBoundsException("index=9"))
        )
        assertEquals(
            PageLoadFeedback.FailKind.READ_FAILED,
            PageLoadFeedback.classify(IllegalStateException("closed"))
        )
    }

    @Test
    fun firstFailureHasSpecificReasonAndPlainRetryHint() {
        val decode = PageLoadFeedback.failureText(PageLoadFeedback.FailKind.DECODE_FAILED, 1)
        assertTrue(decode.startsWith("图片解码失败"))
        assertTrue(decode.endsWith("点按重试"))
        assertFalse(decode.contains("已重试"))

        val read = PageLoadFeedback.failureText(PageLoadFeedback.FailKind.READ_FAILED, 1)
        assertTrue(read.startsWith("页面读取失败"))
        assertTrue(read != decode)

        val range = PageLoadFeedback.failureText(PageLoadFeedback.FailKind.OUT_OF_RANGE, 1)
        assertTrue(range.contains("页码超出范围"))
    }

    @Test
    fun repeatedFailureShowsRetryCountAndEscapeHint() {
        val t2 = PageLoadFeedback.failureText(PageLoadFeedback.FailKind.READ_FAILED, 2)
        assertTrue(t2.contains("已重试 1 次未成功"))
        assertTrue(t2.contains("翻页跳过"))
        val t4 = PageLoadFeedback.failureText(PageLoadFeedback.FailKind.DECODE_FAILED, 4)
        assertTrue(t4.contains("已重试 3 次未成功"))
        // 计数 0/负数异常入参按首次失败兜底，不出现负数次数
        assertFalse(PageLoadFeedback.failureText(PageLoadFeedback.FailKind.DECODE_FAILED, 0).contains("-"))
    }

    @Test
    fun failureCounterTracksPagesIndependentlyAndResetsOnClear() {
        val c = PageLoadFeedback.FailureCounter()
        assertEquals(1, c.record("a#0"))
        assertEquals(2, c.record("a#0"))
        assertEquals(1, c.record("a#1"))
        assertEquals(1, c.record("b#0"))
        assertEquals(2, c.countOf("a#0"))
        c.clear("a#0")
        assertEquals(0, c.countOf("a#0"))
        assertEquals(1, c.record("a#0"))
        assertEquals(1, c.countOf("a#1"))
    }

    @Test
    fun failureCounterEvictsLeastRecentlyUsedBeyondCapacity() {
        val c = PageLoadFeedback.FailureCounter(maxEntries = 3)
        c.record("p0")
        c.record("p1")
        c.record("p2")
        // 访问 p0 使其变为最近使用，随后写 p3 应淘汰 p1
        assertEquals(2, c.record("p0"))
        c.record("p3")
        assertEquals(0, c.countOf("p1"))
        assertEquals(2, c.countOf("p0"))
        assertEquals(1, c.countOf("p2"))
        assertEquals(1, c.countOf("p3"))
        assertEquals(0, c.countOf("missing"))
    }

    @Test
    fun failureCounterNonPositiveCapacityStillKeepsOneEntry() {
        val c = PageLoadFeedback.FailureCounter(maxEntries = 0)
        assertEquals(1, c.record("only"))
        assertEquals(2, c.record("only"))
        assertEquals(2, c.countOf("only"))
        assertEquals(1, c.record("other"))
        assertEquals(0, c.countOf("only"))
    }
}
