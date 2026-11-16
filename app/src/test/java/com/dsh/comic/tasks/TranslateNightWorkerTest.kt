package com.dsh.comic.tasks

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.dsh.comic.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P2-8 夜间翻译调度的判据测试。
 *
 * 重点钉「不该触发」的三种情况：开关关、队列空、队列已在跑。
 * 第三种最容易写漏——重复 start() 会重置 `stopRequested`，把用户刚点的「停止」撤销掉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranslateNightWorkerTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun item(key: String, status: String = TranslateQueue.WAITING) =
        TranslateQueue.Item(bookKey = key, title = key, total = 100, status = status)

    // ---------- 触发条件：纯逻辑 ----------

    @Test
    fun shouldStart_requiresAllThreeConditions() {
        assertTrue(TranslateNightWorker.shouldStart(enabled = true, pending = 3, alreadyRunning = false))

        assertFalse("开关默认关，不能默认跑翻译", TranslateNightWorker.shouldStart(false, 3, false))
        assertFalse("队列空时不触发", TranslateNightWorker.shouldStart(true, 0, false))
        assertFalse("已在跑时重复 start 会撤销用户的停止请求", TranslateNightWorker.shouldStart(true, 3, true))
    }

    @Test
    fun shouldStart_rejectsNegativePending() {
        // pending() 不会返回负数，但纯函数不该因此给出 true
        assertFalse(TranslateNightWorker.shouldStart(true, -1, false))
    }

    // ---------- 设置页副标题 ----------

    @Test
    fun statusText_defaultOff() {
        Prefs.setTranslateNightOn(ctx, false)
        assertEquals("关闭 · 只在你点开始时跑", TranslateNightWorker.statusText(ctx))
    }

    @Test
    fun statusText_enabledButQueueEmpty() {
        Prefs.setTranslateNightOn(ctx, true)
        TranslateQueue.save(ctx, emptyList())
        assertEquals("已开启 · 队列空", TranslateNightWorker.statusText(ctx))
    }

    @Test
    fun statusText_countsOnlyPendingItems() {
        Prefs.setTranslateNightOn(ctx, true)
        TranslateQueue.save(
            ctx,
            listOf(
                item("done", TranslateQueue.DONE),
                item("failed", TranslateQueue.FAILED),
                item("waiting-1"),
                item("waiting-2"),
            ),
        )
        assertEquals("已开启 · 充电后自动跑 2 本", TranslateNightWorker.statusText(ctx))
    }

    @Test
    fun statusText_offIgnoresQueue() {
        Prefs.setTranslateNightOn(ctx, false)
        TranslateQueue.save(ctx, listOf(item("a"), item("b")))
        assertEquals("关闭 · 只在你点开始时跑", TranslateNightWorker.statusText(ctx))
    }

    // ---------- 开关持久化 ----------

    @Test
    fun pref_roundTrip() {
        Prefs.setTranslateNightOn(ctx, false)
        assertFalse(Prefs.translateNightOn(ctx))
        Prefs.setTranslateNightOn(ctx, true)
        assertTrue(Prefs.translateNightOn(ctx))
    }
}
