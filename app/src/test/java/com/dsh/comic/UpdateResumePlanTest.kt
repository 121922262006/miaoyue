package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * R103：更新包下载断点续传 / 换源重来判定纯逻辑测试。
 *
 * 锁住：`Content-Range` 起点必须与本地半截长度一致才能 append，否则一律丢弃重写；
 * 非 2xx 一律换源，不与旧半截混拼。
 */
class UpdateResumePlanTest {

    @Test
    fun parsesContentRangeStartVariants() {
        assertEquals(0L, UpdateResumePlan.parseContentRangeStart("bytes 0-1023/4096"))
        assertEquals(1024L, UpdateResumePlan.parseContentRangeStart("bytes 1024-2047/4096"))
        assertEquals(500L, UpdateResumePlan.parseContentRangeStart("BYTES 500-999/*"))
        assertEquals(7L, UpdateResumePlan.parseContentRangeStart("  bytes 7-7/10  "))
    }

    @Test
    fun rejectsMalformedContentRange() {
        assertNull(UpdateResumePlan.parseContentRangeStart(null))
        assertNull(UpdateResumePlan.parseContentRangeStart(""))
        assertNull(UpdateResumePlan.parseContentRangeStart("bytes */4096"))
        assertNull(UpdateResumePlan.parseContentRangeStart("bytes -1-99/100"))
        assertNull(UpdateResumePlan.parseContentRangeStart("bytes 100-50/100"))
        assertNull(UpdateResumePlan.parseContentRangeStart("items 0-9/10"))
        assertNull(UpdateResumePlan.parseContentRangeStart("bytes 100-/200"))
        assertNull(UpdateResumePlan.parseContentRangeStart("bytes abc-10/20"))
    }

    @Test
    fun ok200AlwaysRestartsFromZero() {
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = true, partialLength = 300, responseCode = 200, contentRangeStart = null),
        )
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = false, partialLength = 0, responseCode = 200, contentRangeStart = null),
        )
    }

    @Test
    fun partial206WithMatchingStartAppends() {
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.APPEND, 300),
            UpdateResumePlan.plan(hasPartial = true, partialLength = 300, responseCode = 206, contentRangeStart = 300),
        )
    }

    @Test
    fun partial206WithMismatchedStartRestarts() {
        // 服务端返回的区间起点不是本地半截长度：不能拼接，丢弃半截从 0 重写
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = true, partialLength = 300, responseCode = 206, contentRangeStart = 0),
        )
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = true, partialLength = 300, responseCode = 206, contentRangeStart = 128),
        )
    }

    @Test
    fun partial206WithoutHeaderRestarts() {
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = true, partialLength = 300, responseCode = 206, contentRangeStart = null),
        )
    }

    @Test
    fun partial206FromZeroWithoutPartialRestarts() {
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = false, partialLength = 0, responseCode = 206, contentRangeStart = 0),
        )
        // 无半截却收到从非 0 开始的 206：同样按 RESTART 从 0 写，等末尾校验兜底
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = false, partialLength = 0, responseCode = 206, contentRangeStart = 512),
        )
    }

    @Test
    fun non2xxSwitchesSource() {
        for (code in listOf(301, 403, 404, 416, 429, 500, 503)) {
            assertEquals(
                "响应码 $code 应换源",
                UpdateResumePlan.Plan(UpdateResumePlan.Action.SWITCH_SOURCE, 0),
                UpdateResumePlan.plan(hasPartial = true, partialLength = 300, responseCode = code, contentRangeStart = null),
            )
        }
    }

    @Test
    fun zeroLengthPartialIsNotAppended() {
        assertEquals(
            UpdateResumePlan.Plan(UpdateResumePlan.Action.RESTART, 0),
            UpdateResumePlan.plan(hasPartial = true, partialLength = 0, responseCode = 206, contentRangeStart = 0),
        )
    }
}
