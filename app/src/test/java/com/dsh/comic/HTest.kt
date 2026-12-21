package com.dsh.comic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [H] 日志开关口径测试。
 *
 * `H.log` 内部写系统日志，纯 JVM 下未 mock 会抛 not mocked；
 * 这里只测不触碰系统日志的纯判定 [H.shouldLog]，不直接调用 `log`。
 */
class HTest {

    @Test
    fun debugBuildWithNonEmptyMessagePassesThrough() {
        // debug 构建放行，非空消息应当通过开关
        assertTrue(H.shouldLog(debug = true, msg = "diag storage access"))
    }

    @Test
    fun releaseBuildSuppressesLogging() {
        // release 构建拦截：无论消息是否非空都不记日志
        assertFalse(H.shouldLog(debug = false, msg = "diag storage access"))
    }

    @Test
    fun emptyMessageIsSuppressedWithoutTouchingLog() {
        // 空消息在 debug 下也被拦截，纯判定路径不触碰系统日志、不抛异常
        assertFalse(H.shouldLog(debug = true, msg = ""))
    }

    @Test
    fun whitespaceMessageIsSuppressedUnderDebug() {
        // 纯空白串（空格 / 换行制表）在 debug 下同样被拦截
        assertFalse(H.shouldLog(debug = true, msg = "   "))
        assertFalse(H.shouldLog(debug = true, msg = "\n\t"))
    }

    @Test
    fun paddedTextStillPassesThrough() {
        // 首尾空白不影响：中间有正文仍放行
        assertTrue(H.shouldLog(debug = true, msg = "  diag storage access  "))
    }
}
