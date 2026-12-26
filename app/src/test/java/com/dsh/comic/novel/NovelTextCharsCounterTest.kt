package com.dsh.comic.novel

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * R21 / v0.13.486：增量字数计数器 [NovelText.CharsCounter] 与全量 [NovelText.charsBefore] 逐点等价回归。
 * 滚动时每帧只续扫一小段，结果必须和从头扫描完全一致。
 */
class NovelTextCharsCounterTest {

    private val sample = "第一章\n  你好，世界！[图片] 段落二\r\n  こんにちは 🌸 终"

    @Test
    fun incrementalMatchesFullScanAtEveryBoundary() {
        val counter = NovelText.CharsCounter()
        for (end in 0..sample.length) {
            assertEquals(
                "end=$end 必须与全量 charsBefore 一致",
                NovelText.charsBefore(sample, end),
                counter.charsBefore(sample, end),
            )
        }
    }

    @Test
    fun incrementalForwardStepsMatchAfterBackwardJump() {
        val counter = NovelText.CharsCounter()
        val ends = intArrayOf(0, 3, 7, 15, 9, 2, 18, sample.length, 11)
        for (end in ends) {
            assertEquals(
                "end=$end 回退/前进后必须与全量一致",
                NovelText.charsBefore(sample, end),
                counter.charsBefore(sample, end),
            )
        }
    }

    @Test
    fun partialImagePlaceholderIsCountedLikeFullScan() {
        val text = "前[图片]后"
        val counter = NovelText.CharsCounter()
        // 第一次停在占位符中间（下标 2/3），下一次继续前进时不能把剩余字符重复计数
        for (end in intArrayOf(2, 3, 4, 5, 6, 7)) {
            assertEquals(
                "end=$end 占位符中间停点必须与全量一致",
                NovelText.charsBefore(text, end),
                counter.charsBefore(text, end),
            )
        }
    }

    @Test
    fun surrogatePairBoundaryMatchesFullScan() {
        val text = "ab🌸cd"
        val counter = NovelText.CharsCounter()
        // 代理对中间截断（下标 3）后继续，不能把低位代理重复算作一个字
        for (end in intArrayOf(1, 3, 4, 5, 6)) {
            assertEquals(
                "end=$end 代理对中间停点必须与全量一致",
                NovelText.charsBefore(text, end),
                counter.charsBefore(text, end),
            )
        }
    }

    @Test
    fun switchingTextDoesNotReusePreviousCount() {
        val a = "一二三四五"
        val b = "一二"
        val counter = NovelText.CharsCounter()
        assertEquals(5, counter.charsBefore(a, 5))
        assertEquals(2, counter.charsBefore(b, 2))
        assertEquals(2, counter.charsBefore(b, 2))
        assertEquals(0, counter.charsBefore("", 0))
    }
}