package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 离线预增强的进度文案（[OfflineEnhanceWorker.progressText]，纯逻辑）。
 *
 * ## 为什么值得单独测
 * Worker 里的 `setProgress(KEY_DONE/KEY_TOTAL/KEY_SAVED)` 从 2026-10-17 起一直在写，
 * 但**没有任何地方读** —— 设置页只有一个开关，用户看不到"在跑还是没跑"。
 * AI 上色 4~5 秒/页、一本 200 页要十几分钟，这段时间零反馈就等于"功能坏了"。
 *
 * 所以这段文案是用户能看到的**唯一**进度反馈，错一个字就会误导
 * （比如 `total` 还没写进去时拼出「正在处理 0/0 页」，看着像卡死了）。
 *
 * 只测纯逻辑：真实现要问 WorkManager 拿阻塞的 `ListenableFuture`，
 * 在单测里既慢又脆，而文案逻辑与它无关。
 */
class OfflineEnhanceProgressTest {

    private fun text(
        running: Int = 0,
        queued: Int = 0,
        done: Int = 0,
        total: Int = 0,
        saved: Int = 0,
        book: Int = 0,
        books: Int = 0,
    ): String = OfflineEnhanceWorker.progressText(running, queued, done, total, saved, book, books)

    @Test
    fun idleWhenNothingScheduled() {
        assertEquals("空闲（插电后自动开始）", text())
    }

    @Test
    fun queuedOnly() {
        // 开关刚打开、还没插电：全部 ENQUEUED
        assertEquals("排队中 3 本（插电后开始）", text(queued = 3))
    }

    @Test
    fun runningWithProgress() {
        assertEquals(
            "正在处理 12/200 页，已存 9 页",
            text(running = 1, done = 12, total = 200, saved = 9)
        )
    }

    @Test
    fun runningWithoutTotalYet() {
        // 刚开跑那一刻 total 还没写进 progress：不能显示 "0/0 页"
        assertEquals("正在处理…", text(running = 1))
    }

    @Test
    fun savedIsOmittedWhenZero() {
        // 一页都还没落盘（全被跳过 / 刚开始）时不要拖一条"已存 0 页"
        assertEquals("正在处理 12/200 页", text(running = 1, done = 12, total = 200, saved = 0))
    }

    @Test
    fun queuedTailIsShownWhenOthersWaiting() {
        assertEquals(
            "正在处理 5/100 页，已存 3 页（还有 2 本排队）",
            text(running = 1, queued = 2, done = 5, total = 100, saved = 3)
        )
    }

    @Test
    fun neverShowsMeaninglessZeroOverZero() {
        // 回归：total 未知时曾经会拼出「正在处理 0/0 页」，看着像卡死
        val s = text(running = 1, queued = 0, done = 0, total = 0, saved = 0)
        assertFalse("total 未知时不能出现 0/0", s.contains("0/0"))
    }

    @Test
    fun negativeRunningFallsBackToQueued() {
        // 防御：调用方传负数是 bug，但不该拼出「正在处理 -1/-1」
        val s = text(running = -1, queued = 2, done = 0, total = 0, saved = 0)
        assertEquals("排队中 2 本（插电后开始）", s)
    }

    // ---- 整库串行后的「第几本」 -------------------------------------------
    //
    // 原来一本一个 Worker，WorkManager 会把它们**全放进线程池**并行跑
    // （真机实测最大并发 11 本，单页 12 s → 85 s）。改成整库一个 Worker 之后，
    // 队列里永远只有 1 个任务，`排队中 N 本` 这句话就没意义了 —— 用户需要的是
    // 「这 24 本里的第几本」，否则「正在处理 12/69 页」会一直停在那儿，
    // 看不出前面还剩多少。

    @Test
    fun bookPositionIsShownWhenKnown() {
        assertEquals(
            "正在处理 第 3/24 本 · 12/69 页，已存 9 页",
            text(running = 1, done = 12, total = 69, saved = 9, book = 3, books = 24)
        )
    }

    @Test
    fun bookPositionIsShownEvenBeforeTotalIsKnown() {
        // 刚换到下一本、页数还没写进 progress：不能退回「正在处理…」把位置也丢了
        assertEquals("正在处理 第 3/24 本", text(running = 1, book = 3, books = 24))
    }

    @Test
    fun bookPositionIsOmittedWhenUnknown() {
        // 旧版本排下的任务没有这两个字段 → 退回原样，不能拼出「第 0/0 本」
        val s = text(running = 1, done = 12, total = 69, saved = 9)
        assertEquals("正在处理 12/69 页，已存 9 页", s)
        assertFalse(s.contains("本 ·"))
    }
}
