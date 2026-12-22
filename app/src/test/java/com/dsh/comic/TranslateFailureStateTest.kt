package com.dsh.comic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 单页翻译失败页内重试的状态规则（v0.13.459）。 */
class TranslateFailureStateTest {

    @Test
    fun failureShowsMessageOnItsPage() {
        val s = TranslateFailureState()
        assertFalse(s.showing)
        s.onFailure(2, "识别失败（超时）")
        assertTrue(s.showing)
        assertEquals(2, s.page)
        assertEquals("识别失败（超时）", s.message)
    }

    @Test
    fun retryAllowedOnlyOnFailedPageAndWhenIdle() {
        val s = TranslateFailureState()
        s.onFailure(2, "翻译失败（网络错误）")
        assertTrue("同页且空闲可重试", s.onRetryRequested(2, jobActive = false))
        assertFalse("任务还在跑时不能叠加第二次重试", s.onRetryRequested(2, jobActive = true))
        assertFalse("别的页不能触发这一页的重试", s.onRetryRequested(1, jobActive = false))
    }

    @Test
    fun retryWhenNothingFailedIsRejected() {
        val s = TranslateFailureState()
        assertFalse(s.onRetryRequested(0, jobActive = false))
    }

    @Test
    fun successOnSamePageClearsFailure() {
        val s = TranslateFailureState()
        s.onFailure(2, "翻译失败（超时）")
        s.onSuccess(1)
        assertTrue("别的页成功不影响本页失败态", s.showing)
        s.onSuccess(2)
        assertFalse("成功必须清掉失败提示", s.showing)
        assertEquals("", s.message)
    }

    @Test
    fun pageChangeClearsOldFailure() {
        val s = TranslateFailureState()
        s.onFailure(2, "这一页没认到文字")
        s.onPageChanged(2)
        assertTrue("同页回调保留失败态", s.showing)
        s.onPageChanged(3)
        assertFalse("翻到别的页清掉提示", s.showing)
    }

    @Test
    fun clearResetsPageAndMessage() {
        val s = TranslateFailureState()
        s.onFailure(0, "这一页没能读出来")
        s.clear()
        assertFalse(s.showing)
        assertEquals(-1, s.page)
        assertEquals("", s.message)
    }
}