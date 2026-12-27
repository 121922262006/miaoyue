package com.dsh.comic

import com.dsh.comic.source.DownloadKeepAliveService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R44：下载前台保活服务 + 唤醒锁门控（A-02）的纯逻辑测试。
 * 不联网、不挂 Context：只钉引用计数、通知权限门控、通知摘要文案与门控常量。
 */
class DownloadKeepAliveTest {

    @Test
    fun refCountAcquireIncrements() {
        assertEquals(1, DownloadKeepAliveService.nextRefCount(0, true))
        assertEquals(3, DownloadKeepAliveService.nextRefCount(2, true))
    }

    @Test
    fun refCountReleaseDecrements() {
        assertEquals(1, DownloadKeepAliveService.nextRefCount(2, false))
        assertEquals(0, DownloadKeepAliveService.nextRefCount(1, false))
    }

    @Test
    fun refCountReleaseNeverGoesNegative() {
        assertEquals(0, DownloadKeepAliveService.nextRefCount(0, false))
        assertEquals(0, DownloadKeepAliveService.nextRefCount(0, false))
    }

    @Test
    fun gateTimeoutIsTenSeconds() {
        assertEquals(10_000L, DownloadKeepAliveService.GATE_TIMEOUT_MS)
    }

    @Test
    fun serviceAllowedBelow33WithoutNotificationPermission() {
        assertTrue(DownloadKeepAliveService.shouldStartService(32, notificationsGranted = false))
        assertTrue(DownloadKeepAliveService.shouldStartService(26, notificationsGranted = false))
    }

    @Test
    fun serviceGatedOn33ByNotificationPermission() {
        assertFalse(DownloadKeepAliveService.shouldStartService(33, notificationsGranted = false))
        assertTrue(DownloadKeepAliveService.shouldStartService(33, notificationsGranted = true))
        assertFalse(DownloadKeepAliveService.shouldStartService(34, notificationsGranted = false))
    }

    @Test
    fun summaryShowsRunningOnly() {
        assertEquals("正在下载 2 项", DownloadQueue.summaryText(2, 0, 0, 0))
    }

    @Test
    fun summaryJoinsAllStatesInOrder() {
        assertEquals(
            "正在下载 1 项 · 排队 3 · 暂停 2 · 等待 Wi-Fi 4",
            DownloadQueue.summaryText(1, 3, 2, 4),
        )
    }

    @Test
    fun summarySkipsZeroCounts() {
        assertEquals("排队 2 · 暂停 1", DownloadQueue.summaryText(0, 2, 1, 0))
        assertEquals("等待 Wi-Fi 5", DownloadQueue.summaryText(0, 0, 0, 5))
    }

    @Test
    fun summaryIdlePlaceholderWhenAllZero() {
        assertEquals("正在准备下载…", DownloadQueue.summaryText(0, 0, 0, 0))
    }
}