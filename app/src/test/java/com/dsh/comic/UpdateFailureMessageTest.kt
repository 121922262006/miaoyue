package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [UpdateFailureMessage.format] 纯 JVM 测试：书名包裹、原因取异常消息/类名/兜底。
 */
class UpdateFailureMessageTest {

    @Test
    fun messageUsesExceptionMessage() {
        val msg = UpdateFailureMessage.format("  海贼王  ", RuntimeException("网络超时"))
        assertEquals("《海贼王》：网络超时", msg)
    }

    @Test
    fun blankMessageFallsBackToClassName() {
        val msg = UpdateFailureMessage.format("航海王", NullPointerException())
        assertEquals("《航海王》：NullPointerException", msg)
    }

    @Test
    fun nullErrorFallsBackToGenericReason() {
        val msg = UpdateFailureMessage.format("漫画", null)
        assertEquals("《漫画》：请求失败", msg)
    }

    @Test
    fun blankTitleFallsBackToUntitled() {
        val msg = UpdateFailureMessage.format("", RuntimeException("网络超时"))
        assertEquals("《未命名》：网络超时", msg)
    }

    @Test
    fun whitespaceTitleFallsBackToUntitled() {
        val msg = UpdateFailureMessage.format("  \t ", null)
        assertEquals("《未命名》：请求失败", msg)
    }
}
