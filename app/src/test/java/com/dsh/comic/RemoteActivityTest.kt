package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [RemoteActivity] 下载进度百分比纯函数契约测试（纯 JVM，不碰 Context / 控件）。
 *
 * 覆盖：正常比例、超出 100% 钳顶、总大小非正归 0。
 */
class RemoteActivityTest {

    @Test
    fun progressPercent_below100() {
        assertEquals(50, RemoteActivity.progressPercent(500, 1000))
    }

    @Test
    fun progressPercent_clampsOver100() {
        assertEquals(100, RemoteActivity.progressPercent(1200, 1000))
    }

    @Test
    fun progressPercent_nonPositiveTotalReturnsZero() {
        assertEquals(0, RemoteActivity.progressPercent(500, 0))
    }
}
