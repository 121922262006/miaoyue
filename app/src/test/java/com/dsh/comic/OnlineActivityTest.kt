package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [OnlineActivity] 详情页状态栏纯函数文案契约测试（纯 JVM，不碰 Context / 控件）。
 *
 * 覆盖：空章节不挂计数、缓存为 0 时不堆「已缓存 0 章」、有缓存时显示计数。
 */
class OnlineActivityTest {

    @Test
    fun detailStatus_emptyChaptersSaysNoChapters() {
        assertEquals("暂无章节", OnlineActivity.detailStatus(0, 0))
    }

    @Test
    fun detailStatus_hidesZeroCachedCount() {
        assertEquals("5 章 · 点一章即抓图入库", OnlineActivity.detailStatus(5, 0))
    }

    @Test
    fun detailStatus_showsCachedCountWhenPresent() {
        assertEquals("5 章 · 已缓存 2 章 · 点一章即抓图入库", OnlineActivity.detailStatus(5, 2))
    }

    @Test
    fun detailTitle_bookNameWins() {
        assertEquals("书名", OnlineActivity.detailTitle("书名", "源名"))
    }

    @Test
    fun detailTitle_fallsBackToSourceName() {
        assertEquals("源名", OnlineActivity.detailTitle("", "源名"))
        assertEquals("源名", OnlineActivity.detailTitle("   ", "源名"))
    }

    @Test
    fun detailTitle_bothBlankFallsBackToUnnamed() {
        assertEquals("未命名", OnlineActivity.detailTitle("", ""))
        assertEquals("未命名", OnlineActivity.detailTitle("   ", "  "))
    }

    @Test
    fun detailTitle_nonBlankIsTrimmed() {
        assertEquals("测试书", OnlineActivity.detailTitle(" 测试书 ", "源"))
    }
}
